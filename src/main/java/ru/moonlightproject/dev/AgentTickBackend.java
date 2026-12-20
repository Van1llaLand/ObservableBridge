package ru.moonlightproject.dev;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;
import org.bukkit.World;
import org.bukkit.entity.Entity;

final class AgentTickBackend implements TickBackend {
    private static final String PACKAGE = "ru.moonlightproject.dev.agent.";
    private static final String FLUID_STATE = "net.minecraft.world.level.material.FluidState";
    private static final ClassValue<ConcurrentHashMap<String, Method>> ACCESSORS = new ClassValue<>() {
        @Override
        protected ConcurrentHashMap<String, Method> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };
    private static final MethodType BEGIN = MethodType.methodType(Object.class, String.class, Object.class, Object.class, Object.class);
    private static final MethodType END = MethodType.methodType(void.class, Object.class, long.class);
    private final MethodHandle register;

    private record Context(World world, int x, int y, int z, String type, int id, UUID uuid) {}

    static TickBackend load(Path dataDirectory, String version, String sha256, String localJar,
                            ClassLoader serverLoader)
            throws IOException, ReflectiveOperationException, InterruptedException {
        Path jar = AgentDownload.locate(dataDirectory, version, sha256, localJar);
        ClassLoader system = ClassLoader.getSystemClassLoader();
        Class<?> agent;
        Class<?> hooks;
        synchronized (system) {
            if (!ready(system, version)) {
                verifyHookVisibility(jar, serverLoader, system);
                Path java = ProcessHandle.current().info().command().map(Path::of).orElseThrow(
                    () -> new IOException("The path to the running JVM is unavailable"));
                ProcessBuilder command = new ProcessBuilder(java.toString(), "--add-modules=jdk.attach", "-cp",
                    jar.toString(), PACKAGE + "Attach", Long.toString(ProcessHandle.current().pid()), jar.toString());
                command.environment().remove("OBSERVABLE_AGENT_GITHUB_TOKEN");
                Process child = command.inheritIO().start();
                try {
                    if (!child.waitFor(25, TimeUnit.SECONDS) || child.exitValue() != 0) {
                        throw new IOException("JVM attach failed. Check the console and -XX:+EnableDynamicAgentLoading.");
                    }
                } finally {
                    if (child.isAlive()) child.destroyForcibly();
                }
            }
            agent = Class.forName(PACKAGE + "ObservableAgent", false, system);
            if (!ready(system, version)) throw new IOException("The Observable Agent did not install its tick hooks");
            hooks = Class.forName(PACKAGE + "TickHooks", true, agent.getClassLoader());
        }
        return new AgentTickBackend(MethodHandles.publicLookup().findStatic(hooks, "register",
            MethodType.methodType(Runnable.class, MethodHandle.class, MethodHandle.class)));
    }

    private static void verifyHookVisibility(Path jar, ClassLoader serverLoader, ClassLoader system) throws IOException {
        for (ClassLoader loader = serverLoader; loader != null; loader = loader.getParent()) {
            if (loader == system) return;
        }
        try (JarFile agent = new JarFile(jar.toFile())) {
            if (agent.getJarEntry("observable-bootstrap.jar") == null) {
                throw new IOException("This server's class loader requires an Observable Agent with bootstrap hooks. "
                    + "Use a build containing observable-bootstrap.jar.");
            }
        }
    }

    private static boolean ready(ClassLoader system, String version) throws ReflectiveOperationException, IOException {
        Class<?> agent;
        try {
            agent = Class.forName(PACKAGE + "ObservableAgent", false, system);
        } catch (ClassNotFoundException absent) {
            return false;
        }
        String installed = agent.getPackage().getImplementationVersion();
        if (!version.substring(1).equals(installed)) {
            throw new IOException("A different Observable Agent version is loaded. Restart the JVM to change versions.");
        }
        return (boolean) agent.getMethod("isReady").invoke(null);
    }

    private AgentTickBackend(MethodHandle register) {
        this.register = register;
    }

    @Override
    public Runnable register(Measurements measurements) {
        Callbacks callbacks = new Callbacks(measurements);
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            MethodHandle begin = lookup.findVirtual(Callbacks.class, "begin", BEGIN).bindTo(callbacks);
            MethodHandle end = lookup.findVirtual(Callbacks.class, "end", END).bindTo(callbacks);
            return (Runnable) this.register.invokeExact(begin, end);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Could not register the Observable Agent callbacks", failure);
        }
    }

    private static final class Callbacks {
        private final Measurements measurements;
        private final ConcurrentHashMap<Object, String> typeNames = new ConcurrentHashMap<>();

        Callbacks(Measurements measurements) {
            this.measurements = measurements;
        }

        Object begin(String kind, Object level, Object subject, Object position) throws ReflectiveOperationException {
            if (kind.equals("CHUNK")) return null;
            World world = (World) invoke(level, "getWorld");
            Context context;
            if (kind.equals("ENTITY")) {
                Entity entity = (Entity) invoke(subject, "getBukkitEntity");
                var location = entity.getLocation();
                context = new Context(world, location.getBlockX(), location.getBlockY(), location.getBlockZ(),
                    entity.getType().getKey().toString(), entity.getEntityId(), entity.getUniqueId());
            } else {
                int x = (int) invoke(position, "getX");
                int y = (int) invoke(position, "getY");
                int z = (int) invoke(position, "getZ");
                String name = this.typeName(kind, subject);
                if (name == null) return null;
                context = new Context(world, x, y, z, name, -1, null);
            }
            this.measurements.onTickStart(context.world, context.x, context.y, context.z, context.type,
                context.id, context.uuid);
            return context;
        }

        void end(Object value, long nanos) {
            Context context = (Context) value;
            this.measurements.onTickEnd(context.world, context.x, context.y, context.z, context.type,
                context.id, context.uuid, nanos);
        }

        private String typeName(String kind, Object subject) throws ReflectiveOperationException {
            // Derive the registry key from the tick target, including fluid in waterlogged blocks.
            String registry = switch (kind) {
                case "BLOCK_ENTITY" -> "BLOCK_ENTITY_TYPE";
                case "SCHEDULED_FLUID" -> "FLUID";
                default -> subject.getClass().getName().equals(FLUID_STATE) ? "FLUID" : "BLOCK";
            };
            Object type = invoke(subject, registry.equals("BLOCK") ? "getBlock" : "getType");
            String cached = this.typeNames.get(type);
            if (cached != null) return cached;
            ClassLoader loader = type.getClass().getClassLoader();
            Class<?> registries = Class.forName("net.minecraft.core.registries.BuiltInRegistries", false, loader);
            Object registryInstance = registries.getField(registry).get(null);
            Class<?> registryType = Class.forName("net.minecraft.core.Registry", false, loader);
            Object key = registryType.getMethod("getKey", Object.class).invoke(registryInstance, type);
            if (key == null) return null;
            String name = key.toString();
            this.typeNames.putIfAbsent(type, name);
            return name;
        }

        private static Object invoke(Object receiver, String methodName) throws ReflectiveOperationException {
            Class<?> type = receiver.getClass();
            var accessors = ACCESSORS.get(type);
            Method method = accessors.get(methodName);
            if (method == null) {
                method = type.getMethod(methodName);
                accessors.putIfAbsent(methodName, method);
            }
            return method.invoke(receiver);
        }
    }
}

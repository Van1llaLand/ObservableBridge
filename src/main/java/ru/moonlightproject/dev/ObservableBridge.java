package ru.moonlightproject.dev;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class ObservableBridge extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {
    private static final String PERMISSION = "observablebridge.profile";
    private static final String ADMIN_PERMISSION = "observablebridge.admin";
    private static final String DEFAULT_UPLOAD_URL = "";

    private static final long RECENT_PROFILE_TTL_MILLIS = 5 * 60_000L;
    private static final long MIN_TELEPORT_INTERVAL_NANOS = 500_000_000L;

    private final Map<UUID, Long> lastRequest = new HashMap<>();
    private final Map<UUID, Long> lastTeleportRequest = new HashMap<>();
    private final Map<UUID, RecentProfile> recentProfiles = new HashMap<>();
    private volatile TickBackend profilers;
    private BukkitTask agentLoadTask;
    private Session session;
    private BukkitTask finishTask;
    private boolean exporting;
    private int maxResultEntries;
    private int maxTrackedEntries;
    private int traceInterval;
    private int deviation;
    private int notifyInterval;
    private boolean allPlayersAllowed;
    private boolean includeJvmArgs;
    private String uploadUrl;
    private boolean diagnosticsEnabled;

    private record Session(UUID owner, Measurements measurements, Runnable registration,
                           int startTick, long startMillis) {}
    private record ProfileTarget(String dimension, boolean entity, int entityId, int x, int y, int z) {}
    private record RecentProfile(long createdMillis, java.util.Set<ProfileTarget> targets) {}

    @Override
    public void onEnable() {
        this.saveDefaultConfig();
        try {
            this.loadSettings();
        } catch (IllegalArgumentException invalid) {
            this.getLogger().severe("Invalid ObservableBridge configuration: " + invalid.getMessage());
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        this.configureTickBackend();
        Bukkit.getMessenger().registerOutgoingPluginChannel(this, ObservableWire.OUT);
        Bukkit.getMessenger().registerIncomingPluginChannel(this, ObservableWire.IN, this::onMessage);
        Bukkit.getPluginManager().registerEvents(this, this);
        var command = this.getCommand("observable");
        if (command == null) {
            this.getLogger().severe("The /observable command is missing from plugin.yml.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        command.setExecutor(this);
        command.setTabCompleter(this);
        this.diagnostic("Diagnostics enabled. Incoming channel: " + ObservableWire.IN
            + "; outgoing channel: " + ObservableWire.OUT + ".");
    }

    private void configureTickBackend() {
        boolean agentEnabled = this.getConfig().getBoolean("agent.enabled", false);
        if (!agentEnabled || this.getConfig().getBoolean("agent.prefer-native", true)) {
            try {
                this.profilers = NativeTickBackend.find(this);
            } catch (LinkageError absent) {
                this.profilers = null;
            }
        }
        if (this.profilers != null) {
            this.getLogger().info("Using the ExoLeaf tick profiler API.");
            return;
        }
        if (!agentEnabled) {
            this.getLogger().warning("Profiling unavailable. Install the ExoLeaf API or enable the Observable Java Agent.");
            return;
        }

        String version = this.getConfig().getString("agent.version");
        String checksum = this.getConfig().getString("agent.sha256");
        this.agentLoadTask = Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                var backend = AgentTickBackend.load(this.getDataFolder().toPath(), version, checksum);
                if (this.isEnabled()) {
                    this.profilers = backend;
                    this.getLogger().info("Using the Observable Java Agent.");
                }
            } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError failure) {
                this.getLogger().warning("Observable Java Agent could not start: " + failure.getMessage());
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
    }

    @Override
    public void onDisable() {
        if (this.agentLoadTask != null) this.agentLoadTask.cancel();
        this.cancel();
        this.profilers = null;
        Bukkit.getMessenger().unregisterIncomingPluginChannel(this);
        Bukkit.getMessenger().unregisterOutgoingPluginChannel(this);
        this.lastRequest.clear();
        this.lastTeleportRequest.clear();
        this.recentProfiles.clear();
        this.exporting = false;
    }

    private void onMessage(String channel, Player player, byte[] payload) {
        this.diagnostic("Received plugin message on " + channel + " (" + payload.length + " bytes, thread "
            + Thread.currentThread().getName() + ").");
        if (!Bukkit.isPrimaryThread()) {
            if (payload.length <= 512) {
                byte[] copy = payload.clone();
                Bukkit.getScheduler().runTask(this, () -> this.onMessage(channel, player, copy));
            }
            return;
        }
        if (!player.isOnline()) {
            this.diagnostic("Ignored message from an offline player.");
            return;
        }
        this.diagnostic("Player lists outbound channel: "
            + player.getListeningPluginChannels().contains(ObservableWire.OUT));

        UUID owner = player.getUniqueId();
        long now = System.nanoTime();
        Long last = this.lastRequest.get(owner);
        if (last != null && now - last < 100_000_000L) {
            this.diagnostic("Dropped request by the per-player rate limit.");
            if (ObservableWire.isTeleportRequest(payload)) {
                player.sendMessage("Observable teleport request rejected: please wait before sending another request.");
            }
            return;
        }
        this.lastRequest.put(owner, now);

        try {
            var request = ObservableWire.request(payload);
            boolean permitted = this.profileAllowed(player);
            String requestType = request.availability() ? "availability"
                : request.teleport() != null ? "teleport" : "profile";
            this.diagnostic("Decoded " + requestType + " request; permitted: " + permitted
                + "; stack sampling: " + request.sample() + ".");
            if (request.availability()) {
                this.send(player, ObservableWire.availability(permitted));
                this.diagnostic("Sent availability response; permitted: " + permitted + ".");
                return;
            }
            if (!permitted) {
                if (request.teleport() == null) this.send(player, ObservableWire.availability(false));
                else player.sendMessage("Observable teleport rejected: you do not have permission to profile.");
                this.diagnostic("Rejected request from player without profile access.");
                return;
            }
            if (request.teleport() != null) {
                Long lastTeleport = this.lastTeleportRequest.get(owner);
                if (lastTeleport != null && now - lastTeleport < MIN_TELEPORT_INTERVAL_NANOS) {
                    player.sendMessage("Observable teleport rejected: please wait before sending another request.");
                    this.diagnostic("Dropped profile-teleport request by the per-player teleport rate limit.");
                    return;
                }
                this.lastTeleportRequest.put(owner, now);
                try {
                    this.teleportFromProfile(player, request.teleport());
                } catch (RuntimeException failure) {
                    player.sendMessage("Observable teleport failed: " + this.failureReason(failure));
                    this.getLogger().warning("Profile teleport failed for " + player.getUniqueId() + ": "
                        + this.failureReason(failure));
                }
                return;
            }
            this.startProfile(player, request.seconds(), request.sample());
        } catch (IOException malformed) {
            this.diagnostic("Rejected malformed request (" + payload.length + " bytes): " + malformed.getMessage());
            if (ObservableWire.isTeleportRequest(payload)) {
                player.sendMessage("Observable teleport rejected: invalid request data (" + malformed.getMessage() + ").");
            }
        }
    }

    private boolean startProfile(Player player, int seconds, boolean sample) throws IOException {
        if (this.session != null || this.exporting) {
            player.sendMessage("A profile is already running.");
            return false;
        }
        TickBackend backend = this.profilers;
        if (backend == null) {
            player.sendMessage("The tick profiler is unavailable. Check the server log.");
            return false;
        }
        Measurements measurements = new Measurements(this.maxResultEntries, this.maxTrackedEntries, sample,
            this.traceInterval, this.deviation);
        Runnable registration;
        try {
            registration = backend.register(measurements);
        } catch (IllegalStateException busy) {
            measurements.requestSamplerStop();
            player.sendMessage("The tick profiler is in use.");
            return false;
        }
        long startNanos = System.nanoTime();
        long startMillis = System.currentTimeMillis();
        long durationMillis = seconds * 1000L;
        this.session = new Session(player.getUniqueId(), measurements, registration, Bukkit.getCurrentTick(), startMillis);
        try {
            this.broadcast(ObservableWire.started(startMillis + durationMillis));
            player.sendMessage("Observable profile started for " + seconds + " seconds.");
            this.finishTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
                long end = startNanos + durationMillis * 1_000_000L;
                if (System.nanoTime() - end >= 0) this.finish();
            }, 1L, 1L);
            return true;
        } catch (IOException | RuntimeException failure) {
            this.cancel();
            throw failure;
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) {
            sender.sendMessage("You do not have permission to use this command.");
            return true;
        }
        if (args.length == 0) {
            sender.sendMessage("/observable config | run <seconds> | allow <player> | deny <player>");
            sender.sendMessage("/observable set <setting> <value> | tp <dimension> position <x> <y> <z>");
            sender.sendMessage("/observable tp <dimension> entity <id> | reset | reload");
            sender.sendMessage("Limits: maxTrackedEntries and maxResultEntries; 0 means unlimited.");
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "config" -> this.showConfig(sender);
            case "run" -> this.runCommand(sender, args);
            case "allow" -> this.setPlayerAccess(sender, args, true);
            case "deny" -> this.setPlayerAccess(sender, args, false);
            case "set" -> this.setCommand(sender, args);
            case "tp" -> this.teleportCommand(sender, args);
            case "reset" -> this.resetSettings(sender);
            case "reload" -> this.reloadSettings(sender);
            default -> sender.sendMessage("Unknown subcommand. Use /observable for help.");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission(ADMIN_PERMISSION)) return List.of();
        if (args.length == 1) return this.complete(args[0],
            List.of("config", "run", "allow", "deny", "set", "tp", "reset", "reload"));
        if ((args[0].equalsIgnoreCase("allow") || args[0].equalsIgnoreCase("deny")) && args.length == 2) {
            List<String> names = new ArrayList<>();
            for (Player player : Bukkit.getOnlinePlayers()) names.add(player.getName());
            return this.complete(args[1], names);
        }
        if (args[0].equalsIgnoreCase("set")) {
            if (args.length == 2) return this.complete(args[1], List.of("maxTrackedEntries", "maxResultEntries",
                "traceInterval", "deviation", "notifyInterval", "allPlayersAllowed", "includeJvmArgs", "uploadURL"));
            if (args.length == 3 && List.of("allplayersallowed", "includejvmargs", "diagnosticsenabled")
                    .contains(args[1].toLowerCase(Locale.ROOT))) return this.complete(args[2], List.of("true", "false"));
        }
        if (args[0].equalsIgnoreCase("tp") && args.length == 2) {
            List<String> worlds = new ArrayList<>();
            for (World world : Bukkit.getWorlds()) worlds.add(world.getKey().toString());
            return this.complete(args[1], worlds);
        }
        if (args[0].equalsIgnoreCase("tp") && args.length == 3) {
            return this.complete(args[2], List.of("position", "entity"));
        }
        return List.of();
    }

    private List<String> complete(String prefix, List<String> values) {
        String normalized = prefix.toLowerCase(Locale.ROOT);
        return values.stream().filter(value -> value.toLowerCase(Locale.ROOT).startsWith(normalized)).toList();
    }

    private void runCommand(CommandSender sender, String[] args) {
        if (args.length != 2 || !(sender instanceof Player player)) {
            sender.sendMessage("Usage: /observable run <seconds> (run it as a player)");
            return;
        }
        int seconds;
        try {
            seconds = Integer.parseInt(args[1]);
        } catch (NumberFormatException invalid) {
            sender.sendMessage("Duration must be a whole number from 1 to 3600 seconds.");
            return;
        }
        if (seconds < 1 || seconds > 3600) {
            sender.sendMessage("Duration must be between 1 and 3600 seconds.");
            return;
        }
        try {
            this.startProfile(player, seconds, false);
        } catch (IOException error) {
            sender.sendMessage("Could not start the Observable profile: " + error.getMessage());
        }
    }

    private void setPlayerAccess(CommandSender sender, String[] args, boolean allow) {
        if (args.length != 2) {
            sender.sendMessage("Usage: /observable " + (allow ? "allow" : "deny") + " <online-player|uuid>");
            return;
        }
        UUID id;
        Player target = Bukkit.getPlayerExact(args[1]);
        if (target != null) {
            id = target.getUniqueId();
        } else {
            try {
                id = UUID.fromString(args[1]);
            } catch (IllegalArgumentException invalid) {
                sender.sendMessage("Player must be online or specified by UUID.");
                return;
            }
        }
        List<String> allowed = new ArrayList<>(this.getConfig().getStringList("access.allowed-players"));
        String value = id.toString();
        boolean changed = allow ? !allowed.contains(value) : allowed.remove(value);
        if (allow && changed) allowed.add(value);
        this.getConfig().set("access.allowed-players", allowed);
        this.saveConfig();
        this.loadSettings();
        sender.sendMessage((allow ? "Allowed " : "Denied ") + (target == null ? value : target.getName()) + ".");
    }

    private void setCommand(CommandSender sender, String[] args) {
        if (args.length != 3) {
            sender.sendMessage("Usage: /observable set <setting> <value>");
            return;
        }
        String setting = args[1].toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
        String value = args[2];
        String path;
        Object parsed;
        try {
            switch (setting) {
                case "maxtrackedentries" -> {
                    parsed = parseInt(value, 0, Integer.MAX_VALUE);
                    path = "profiler.max-tracked-entries";
                }
                case "maxresultentries" -> {
                    parsed = parseInt(value, 0, Integer.MAX_VALUE);
                    path = "profiler.max-result-entries";
                }
                case "traceinterval" -> {
                    parsed = parseInt(value, 1, 60_000);
                    path = "profiler.trace-interval-ms";
                }
                case "deviation" -> {
                    parsed = parseInt(value, 0, 1_000);
                    path = "profiler.deviation-ms";
                }
                case "notifyinterval" -> {
                    parsed = parseInt(value, 0, Integer.MAX_VALUE);
                    path = "profiler.notify-interval-ms";
                }
                case "allplayersallowed" -> {
                    parsed = parseBoolean(value);
                    path = "access.all-players-allowed";
                }
                case "includejvmargs" -> {
                    parsed = parseBoolean(value);
                    path = "diagnostics.include-jvm-args";
                }
                case "diagnosticsenabled" -> {
                    parsed = parseBoolean(value);
                    path = "diagnostics.enabled";
                }
                case "uploadurl" -> {
                    parsed = value.equalsIgnoreCase("off") || value.equalsIgnoreCase("none") ? "" : value;
                    validateUploadUrl((String) parsed);
                    path = "profiler.upload-url";
                }
                default -> {
                    sender.sendMessage("Unknown setting. Use /observable config for supported settings.");
                    return;
                }
            }
        } catch (IllegalArgumentException invalid) {
            sender.sendMessage("Invalid value: " + invalid.getMessage());
            return;
        }
        this.getConfig().set(path, parsed);
        this.loadSettings();
        this.saveConfig();
        sender.sendMessage("Set " + args[1] + " to " + parsed + ".");
    }

    private void showConfig(CommandSender sender) {
        sender.sendMessage("ObservableBridge settings:");
        sender.sendMessage("maxTrackedEntries=" + this.maxTrackedEntries + ", maxResultEntries=" + this.maxResultEntries);
        sender.sendMessage("traceInterval=" + this.traceInterval + "ms, deviation=" + this.deviation
            + "ms, notifyInterval=" + this.notifyInterval + "ms");
        sender.sendMessage("allPlayersAllowed=" + this.allPlayersAllowed + ", includeJvmArgs=" + this.includeJvmArgs);
        sender.sendMessage("uploadURL=" + (this.uploadUrl.isBlank() ? "off" : this.uploadUrl));
        sender.sendMessage("diagnostics.enabled=" + this.diagnosticsEnabled);
    }

    private void resetSettings(CommandSender sender) {
        this.getConfig().set("profiler.max-result-entries", 0);
        this.getConfig().set("profiler.max-tracked-entries", 0);
        this.getConfig().set("profiler.trace-interval-ms", 3);
        this.getConfig().set("profiler.deviation-ms", 1);
        this.getConfig().set("profiler.notify-interval-ms", 7_200_000);
        this.getConfig().set("profiler.upload-url", DEFAULT_UPLOAD_URL);
        this.getConfig().set("access.all-players-allowed", false);
        this.getConfig().set("access.allowed-players", List.of());
        this.getConfig().set("diagnostics.include-jvm-args", false);
        this.getConfig().set("diagnostics.enabled", false);
        this.loadSettings();
        this.saveConfig();
        sender.sendMessage("ObservableBridge settings reset to defaults.");
    }

    private void reloadSettings(CommandSender sender) {
        this.reloadConfig();
        try {
            this.loadSettings();
            sender.sendMessage("ObservableBridge configuration reloaded.");
        } catch (IllegalArgumentException invalid) {
            sender.sendMessage("Invalid configuration: " + invalid.getMessage());
        }
    }

    private void teleportFromProfile(Player player, ObservableWire.Teleport target) {
        RecentProfile recent = this.recentProfiles.get(player.getUniqueId());
        long now = System.currentTimeMillis();
        if (recent == null || now - recent.createdMillis() < 0 || now - recent.createdMillis() > RECENT_PROFILE_TTL_MILLIS) {
            this.recentProfiles.remove(player.getUniqueId());
            player.sendMessage("Run a fresh profile before teleporting to a result.");
            return;
        }
        ProfileTarget authorized = new ProfileTarget(target.dimension(), target.isEntity(), target.entityId(),
            target.x(), target.y(), target.z());
        if (!recent.targets().contains(authorized)) {
            player.sendMessage("That location is not part of your latest Observable profile.");
            this.diagnostic("Rejected teleport target not present in the player's latest profile.");
            return;
        }

        World world = null;
        for (World candidate : Bukkit.getWorlds()) {
            if (candidate.getKey().toString().equals(target.dimension())) {
                world = candidate;
                break;
            }
        }
        if (world == null) {
            player.sendMessage("Observable teleport rejected: dimension is not loaded (" + target.dimension() + ").");
            return;
        }
        if (target.isEntity()) {
            for (Entity entity : world.getEntities()) {
                if (entity.getEntityId() != target.entityId()) continue;
                if (entity instanceof Player hidden && !player.canSee(hidden)) {
                    player.sendMessage("Observable teleport rejected: the profiled player is hidden from you.");
                    return;
                }
                try {
                    player.teleportAsync(entity.getLocation()).whenComplete((success, error) ->
                        this.teleportFeedback(player, "Teleported to the selected profile entity.", success, error));
                } catch (RuntimeException failure) {
                    player.sendMessage("Observable teleport failed: " + this.failureReason(failure));
                }
                return;
            }
            player.sendMessage("Observable teleport rejected: the selected entity is no longer available in " + target.dimension() + ".");
            return;
        }

        int y = target.y() + 1;
        if (y < world.getMinHeight() || y >= world.getMaxHeight()) {
            player.sendMessage("Observable teleport rejected: the profile position is outside this world's build height.");
            return;
        }
        Location destination = new Location(world, target.x() + 0.5, y, target.z() + 0.5,
            player.getLocation().getYaw(), player.getLocation().getPitch());
        if (!world.getWorldBorder().isInside(destination)) {
            player.sendMessage("Observable teleport rejected: the profile position is outside this world's border.");
            return;
        }
        try {
            player.teleportAsync(destination).whenComplete((success, error) ->
                this.teleportFeedback(player, "Teleported to the selected profile position.", success, error));
        } catch (RuntimeException failure) {
            player.sendMessage("Observable teleport failed: " + this.failureReason(failure));
        }
    }

    private void teleportCommand(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("This subcommand can only be used by a player.");
            return;
        }
        if (args.length < 4) {
            sender.sendMessage("Usage: /observable tp <dimension> position <x> <y> <z>");
            sender.sendMessage("   or: /observable tp <dimension> entity <id>");
            return;
        }
        World world = null;
        for (World candidate : Bukkit.getWorlds()) {
            if (candidate.getKey().toString().equalsIgnoreCase(args[1])
                    || candidate.getName().equalsIgnoreCase(args[1])) {
                world = candidate;
                break;
            }
        }
        if (world == null) {
            sender.sendMessage("Unknown or unloaded dimension: " + args[1]);
            return;
        }
        if (args[2].equalsIgnoreCase("position") && args.length == 6) {
            try {
                double x = Double.parseDouble(args[3]);
                double y = Double.parseDouble(args[4]);
                double z = Double.parseDouble(args[5]);
                if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
                    throw new NumberFormatException("coordinates must be finite");
                }
                Location destination = new Location(world, x, y, z, 0.0F, 0.0F);
                player.teleportAsync(destination).whenComplete((success, error) -> this.teleportFeedback(player,
                    "Teleported to " + args[1] + " " + x + " " + y + " " + z + ".", success, error));
            } catch (NumberFormatException invalid) {
                sender.sendMessage("Coordinates must be finite numbers.");
            }
            return;
        }
        if (args[2].equalsIgnoreCase("entity") && args.length == 4) {
            int entityId;
            try {
                entityId = Integer.parseInt(args[3]);
            } catch (NumberFormatException invalid) {
                sender.sendMessage("Entity id must be a whole number.");
                return;
            }
            for (Entity entity : world.getEntities()) {
                if (entity.getEntityId() == entityId) {
                    if (entity instanceof Player target && !player.canSee(target)) break;
                    player.teleportAsync(entity.getLocation()).whenComplete((success, error) -> this.teleportFeedback(player,
                        "Teleported to entity " + entityId + ".", success, error));
                    return;
                }
            }
            sender.sendMessage("Entity " + entityId + " was not found in " + args[1] + ".");
            return;
        }
        sender.sendMessage("Usage: /observable tp <dimension> position <x> <y> <z>");
        sender.sendMessage("   or: /observable tp <dimension> entity <id>");
    }

    private String failureReason(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    private void teleportFeedback(Player player, String successMessage, Boolean success, Throwable error) {
        if (!this.isEnabled()) return;
        try {
            Bukkit.getScheduler().runTask(this, () -> {
                if (!player.isOnline()) return;
                if (error != null) {
                    player.sendMessage("Observable teleport failed: " + this.failureReason(error));
                } else if (Boolean.TRUE.equals(success)) {
                    player.sendMessage(successMessage);
                } else {
                    player.sendMessage("Observable teleport failed: the server cancelled or denied the teleport.");
                }
            });
        } catch (IllegalPluginAccessException disabledDuringCallback) {
            this.getLogger().fine("Teleport completed while the plugin was shutting down.");
        }
    }

    private static int parseInt(String value, int minimum, int maximum) {
        int parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("expected a whole number");
        }
        if (parsed < minimum || parsed > maximum) {
            throw new IllegalArgumentException("value must be between " + minimum + " and " + maximum);
        }
        return parsed;
    }

    private static boolean parseBoolean(String value) {
        if (value.equalsIgnoreCase("true")) return true;
        if (value.equalsIgnoreCase("false")) return false;
        throw new IllegalArgumentException("expected true or false");
    }

    private static void validateUploadUrl(String url) {
        if (url.isBlank()) return;
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("upload URL must be a valid HTTP(S) URL");
        }
        String scheme = uri.getScheme();
        if (uri.getHost() == null || !("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("upload URL must be an absolute HTTP(S) URL");
        }
    }

    private void loadSettings() {
        int resultLimit = this.getConfig().getInt("profiler.max-result-entries", 0);
        int trackingLimit = this.getConfig().getInt("profiler.max-tracked-entries", 0);
        int interval = this.getConfig().getInt("profiler.trace-interval-ms", 3);
        int jitter = this.getConfig().getInt("profiler.deviation-ms", 1);
        int notificationInterval = this.getConfig().getInt("profiler.notify-interval-ms", 7_200_000);
        String target = this.getConfig().getString("profiler.upload-url", DEFAULT_UPLOAD_URL);
        if (resultLimit < 0 || trackingLimit < 0) throw new IllegalArgumentException("profiler limits cannot be negative");
        if (interval < 1 || interval > 60_000) throw new IllegalArgumentException("trace-interval-ms must be 1..60000");
        if (jitter < 0 || jitter > 1_000) throw new IllegalArgumentException("deviation-ms must be 0..1000");
        if (notificationInterval < 0) throw new IllegalArgumentException("notify-interval-ms cannot be negative");
        validateUploadUrl(target == null ? "" : target);
        this.maxResultEntries = resultLimit;
        this.maxTrackedEntries = trackingLimit;
        this.traceInterval = interval;
        this.deviation = jitter;
        this.notifyInterval = notificationInterval;
        this.uploadUrl = target == null ? "" : target;
        this.allPlayersAllowed = this.getConfig().getBoolean("access.all-players-allowed", false);
        this.includeJvmArgs = this.getConfig().getBoolean("diagnostics.include-jvm-args", false);
        this.diagnosticsEnabled = this.getConfig().getBoolean("diagnostics.enabled", false);
    }

    private void finish() {
        Session completed = this.session;
        if (completed == null) return;
        this.cancel();
        int ticks = Math.max(1, Bukkit.getCurrentTick() - completed.startTick());
        Player owner = Bukkit.getPlayer(completed.owner());
        if (!this.allowed(owner)) {
            this.sendInactive();
            return;
        }
        long durationMillis = Math.max(0L, System.currentTimeMillis() - completed.startMillis());
        ObservableWire.Diagnostics diagnostics = this.diagnostics(completed, owner, durationMillis);
        String uploadEndpoint = this.uploadUrl;
        try {
            this.send(owner, ObservableWire.signal("ProfilingCompleted"));
        } catch (IOException | RuntimeException error) {
            this.getLogger().warning("Could not encode completion: " + error.getMessage());
        }

        this.exporting = true;
        // The next scheduler cycle puts a server-tick boundary between close and exporting.
        Bukkit.getScheduler().runTask(this, () -> Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                boolean drained;
                try {
                    drained = completed.measurements().awaitQuiescence(10_000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for tick callbacks", interrupted);
                }
                if (!drained) {
                    throw new IOException("Tick callbacks did not finish within 10 seconds");
                }
                completed.measurements().stopSampling();
                Measurements.Snapshot snapshot = completed.measurements().snapshot();
                java.util.Set<ProfileTarget> visitTargets = new HashSet<>();
                for (ObservableWire.Row row : snapshot.rows()) {
                    boolean entity = row.entityId() >= 0;
                    visitTargets.add(new ProfileTarget(row.world(), entity, entity ? row.entityId() : 0, row.x(), row.y(), row.z()));
                }
                java.util.Set<ProfileTarget> safeVisitTargets = java.util.Set.copyOf(visitTargets);
                if (snapshot.trackingTruncated()) {
                    this.getLogger().warning("Profiler reached max-tracked-entries; some entries were not tracked.");
                }
                if (snapshot.resultTruncated()) {
                    this.getLogger().info("Profiler report limited to max-result-entries; retaining highest cumulative tick times.");
                }
                String link = null;
                if (uploadEndpoint != null && !uploadEndpoint.isBlank()) {
                    try {
                        byte[] report = ObservableWire.reportJson(snapshot.rows(), ticks, snapshot.traces(), diagnostics);
                        link = ProfileUploader.upload(uploadEndpoint, report);
                        this.getLogger().info("Uploaded Observable profile successfully.");
                    } catch (IOException uploadFailure) {
                        this.getLogger().warning("Could not upload Observable profile: " + uploadFailure.getMessage());
                    }
                }
                List<byte[]> reply = ObservableWire.result(snapshot.rows(), ticks, link, snapshot.traces());
                Bukkit.getScheduler().runTask(this, () -> {
                    this.exporting = false;
                    Player recipient = Bukkit.getPlayer(completed.owner());
                    this.sendInactive();
                    if (recipient == owner && this.allowed(recipient)) {
                        this.recentProfiles.clear();
                        this.recentProfiles.put(completed.owner(), new RecentProfile(System.currentTimeMillis(), safeVisitTargets));
                        this.send(recipient, reply);
                    }
                });
            } catch (IOException | RuntimeException error) {
                completed.measurements().stopSampling();
                this.getLogger().warning("Could not export Observable profile: " + error.getMessage());
                if (this.isEnabled()) Bukkit.getScheduler().runTask(this, () -> {
                    this.exporting = false;
                    this.sendInactive();
                });
            }
        }));
    }

    private boolean allowed(Player player) {
        return player != null && player.isOnline() && this.profileAllowed(player);
    }

    private boolean profileAllowed(Player player) {
        return player.hasPermission(PERMISSION) || player.hasPermission(ADMIN_PERMISSION) || this.allPlayersAllowed
            || this.getConfig().getStringList("access.allowed-players").contains(player.getUniqueId().toString());
    }

    private ObservableWire.Diagnostics diagnostics(Session completed, Player owner, long durationMillis) {
        Runtime runtime = Runtime.getRuntime();
        StringBuilder system = new StringBuilder()
            .append("Java: ").append(System.getProperty("java.version")).append('\n')
            .append("OS: ").append(System.getProperty("os.name")).append(' ')
            .append(System.getProperty("os.version")).append(" (").append(System.getProperty("os.arch")).append(")\n")
            .append("Processors: ").append(runtime.availableProcessors()).append('\n')
            .append("Max memory: ").append(runtime.maxMemory()).append('\n');
        if (this.includeJvmArgs) {
            system.append("JVM arguments: ")
                .append(String.join(" ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
        } else {
            system.append("JVM arguments: <REDACTED>");
        }
        StringBuilder plugins = new StringBuilder();
        for (var plugin : Bukkit.getPluginManager().getPlugins()) {
            if (!plugins.isEmpty()) plugins.append('\n');
            plugins.append(plugin.getName()).append(' ').append(plugin.getPluginMeta().getVersion());
        }
        return new ObservableWire.Diagnostics(owner.getUniqueId().toString(), completed.startMillis(),
            durationMillis, Bukkit.getBukkitVersion(), "Paper/ExoLeaf",
            "ObservableBridge " + this.getPluginMeta().getVersion(), system.toString(), plugins.toString());
    }

    private void diagnostic(String message) {
        if (this.diagnosticsEnabled) this.getLogger().info("[diagnostics] " + message);
    }

    private void send(Player player, List<byte[]> packets) {
        for (byte[] packet : packets) player.sendPluginMessage(this, ObservableWire.OUT, packet);
    }

    private void broadcast(List<byte[]> packets) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.getListeningPluginChannels().contains(ObservableWire.OUT)) this.send(player, packets);
        }
    }

    private void sendInactive() {
        try {
            this.broadcast(ObservableWire.signal("ProfilerInactive"));
        } catch (IOException failure) {
            this.getLogger().warning("Could not encode profiler status: " + failure.getMessage());
        }
    }

    private void cancel() {
        if (this.finishTask != null) this.finishTask.cancel();
        this.finishTask = null;
        if (this.session != null) {
            this.session.measurements().stopCollecting();
            this.session.registration().run();
        }
        this.session = null;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID owner = event.getPlayer().getUniqueId();
        this.lastRequest.remove(owner);
        this.lastTeleportRequest.remove(owner);
        this.recentProfiles.remove(owner);
        if (this.session != null && this.session.owner().equals(owner)) {
            this.cancel();
            this.sendInactive();
        }
    }
}

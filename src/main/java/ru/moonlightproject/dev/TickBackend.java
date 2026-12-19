package ru.moonlightproject.dev;

interface TickBackend {
    Runnable register(Measurements measurements);
}

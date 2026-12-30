package com.skyofyao.huiji;

/** Camera session readiness follows the current Surface and view geometry, not just a non-null device. */
final class CameraPreviewState {
    static final class Ticket {
        final Object surface;
        final int width, height, rotation, cameraGeneration, revision;
        Ticket(Object surface, int width, int height, int rotation, int generation, int revision) {
            this.surface = surface; this.width = width; this.height = height;
            this.rotation = rotation; cameraGeneration = generation; this.revision = revision;
        }
    }

    private Object surface;
    private int width, height, rotation, revision;
    private Ticket ready;

    synchronized boolean observe(Object current, int w, int h, int r) {
        if (surface == current && width == w && height == h && rotation == r) return false;
        surface = current; width = w; height = h; rotation = r;
        revision++; ready = null;
        return true;
    }

    synchronized void destroyed(Object oldSurface) {
        if (surface != oldSurface) return;
        surface = null; revision++; ready = null;
    }

    synchronized void detached() { revision++; ready = null; }

    synchronized Ticket request(int generation) {
        return surface == null || width <= 0 || height <= 0 ? null
                : new Ticket(surface, width, height, rotation, generation, revision);
    }

    private boolean current(Ticket ticket, int generation) {
        return ticket != null && surface != null && ticket.surface == surface
                && ticket.width == width && ticket.height == height && ticket.rotation == rotation
                && ticket.revision == revision && ticket.cameraGeneration == generation;
    }

    synchronized boolean markReady(Ticket ticket, int generation) {
        if (!current(ticket, generation)) return false;
        ready = ticket; return true;
    }

    synchronized boolean isReady(int generation) { return current(ready, generation); }
}

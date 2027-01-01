package dev.lantahur.lab;

import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Only an approved candidate from the current request can replace a preview. */
public final class PreviewGate {
    public enum Verdict { ALLOW, BLOCK, REVIEW, ERROR }
    private final Set<String> catalogue;
    private final AtomicLong serial = new AtomicLong();
    private String visible;
    private boolean pending;

    public PreviewGate(Set<String> reviewed) { catalogue = Set.copyOf(reviewed); }
    public synchronized long begin() { pending = true; return serial.incrementAndGet(); }
    public synchronized void cancel() { pending = false; }
    public synchronized String visible() { return visible; }

    public synchronized boolean finish(long id, String candidate, Verdict verdict) {
        if (!pending || id != serial.get()) return false;
        pending = false;
        if (verdict != Verdict.ALLOW || candidate == null || !catalogue.contains(candidate)) {
            return false;
        }
        visible = candidate;
        return true;
    }
}

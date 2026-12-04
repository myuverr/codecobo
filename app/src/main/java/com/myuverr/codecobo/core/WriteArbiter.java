// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core;

/** Process-wide write arbitration; manual work preempts automatic work, never a probe. */
public final class WriteArbiter {
    public static final WriteArbiter SHARED = new WriteArbiter();
    private enum Kind { MANUAL, AUTOMATIC, PROBE }
    private Lease owner;
    private long probeVersion;

    public final class Lease implements AutoCloseable {
        private final Kind kind;

        private Lease(Kind kind) {
            this.kind = kind;
        }

        public boolean current() {
            synchronized (WriteArbiter.this) {
                return owner == this;
            }
        }

        @Override
        public void close() {
            synchronized (WriteArbiter.this) {
                if (owner == this) {
                    owner = null;
                    if (kind == Kind.PROBE) probeVersion++;
                }
            }
        }
    }

    public synchronized Lease manual() {
        return probing() ? null : (owner = new Lease(Kind.MANUAL));
    }

    public synchronized Lease probe() {
        if (owner != null) return null;
        probeVersion++;
        return owner = new Lease(Kind.PROBE);
    }

    public synchronized boolean probing() {
        return owner != null && owner.kind == Kind.PROBE;
    }

    /** Queued observations or restore requests must not cross either edge of a probe. */
    public synchronized long probeVersion() {
        return probeVersion;
    }

    public synchronized Lease automatic(long queuedProbeVersion) {
        return queuedProbeVersion == probeVersion && owner == null ? (owner = new Lease(Kind.AUTOMATIC)) : null;
    }

    public synchronized void cancelAutomatic() {
        if (owner != null && owner.kind == Kind.AUTOMATIC)
            owner = null;
    }
}

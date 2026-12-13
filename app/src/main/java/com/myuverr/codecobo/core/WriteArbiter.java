// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.core;

/** Process-wide write arbitration; manual work preempts automatic work, never a probe. */
public final class WriteArbiter {
    public static final WriteArbiter SHARED = new WriteArbiter();
    private enum Kind { MANUAL, AUTOMATIC, PROBE }
    private Lease owner;
    // An admitted system call survives revocation of its business lease.
    private Lease automaticSetter;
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

        boolean beginAutomaticSetter() {
            synchronized (WriteArbiter.this) {
                if (kind != Kind.AUTOMATIC || owner != this || automaticSetter != null) return false;
                automaticSetter = this;
                return true;
            }
        }

        public void finishAutomaticSetter() {
            synchronized (WriteArbiter.this) {
                if (automaticSetter == this) automaticSetter = null;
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
        if (owner != null || automaticSetter != null) return null;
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

    public synchronized boolean automaticEligible(long queuedProbeVersion) {
        return queuedProbeVersion == probeVersion && !probing();
    }

    public synchronized Lease automatic(long queuedProbeVersion) {
        return automaticEligible(queuedProbeVersion) && owner == null && automaticSetter == null
            ? (owner = new Lease(Kind.AUTOMATIC)) : null;
    }

    public synchronized void cancelAutomatic() {
        if (owner != null && owner.kind == Kind.AUTOMATIC)
            owner = null;
    }
}

// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform;

import android.content.Context;
import android.os.*;
import com.myuverr.codecobo.core.WriteArbiter;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** Resolves connected devices from system events with bounded waits. */
final class DeviceConnectionChecks {
    private DeviceConnectionChecks() {}
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final Map<Context, State> states = new IdentityHashMap<>();

    /** Receipt deadline includes time queued behind Binder calls. */
    static final class Completion implements Runnable {
        private final Context context;
        private final Runnable callback;
        private static final long RECEIPT_BUDGET_MILLIS = 10_000;
        final long deadline = SystemClock.elapsedRealtime() + RECEIPT_BUDGET_MILLIS;
        final long probeVersion;
        final String id = RestoreTrace.id();
        private boolean completed;
        Completion(Context context, Runnable callback) {
            this(context, callback, WriteArbiter.SHARED.probeVersion());
        }
        Completion(Context context, Runnable callback, long probeVersion) {
            this.context = context;
            this.callback = callback;
            this.probeVersion = probeVersion;
            if (callback != null)
                main.postDelayed(this, Math.max(0, deadline - SystemClock.elapsedRealtime()));
        }
        boolean isExpired() {
            return SystemClock.elapsedRealtime() >= deadline;
        }
        boolean canRestore() {
            return !isExpired() && WriteArbiter.SHARED.automaticEligible(probeVersion);
        }
        @Override
        public void run() {
            if (callback == null)
                return;
            if (Looper.myLooper() != main.getLooper()) {
                main.post(this);
                return;
            }
            if (completed)
                return;
            completed = true;
            main.removeCallbacks(this);
            try {
                callback.run();
            } catch (RuntimeException e) {
                RestoreTrace.failure(context, "", "connection_check", "connection.receipt_failed", e);
            }
        }
    }
    private record Request(String address, boolean appearing, boolean restore, String source, Completion done,
        long epoch, int associationId, long session, BooleanSupplier eligible) {
        boolean current() {
            return !done.isExpired() && eligible.getAsBoolean();
        }
        boolean companion() {
            return associationId >= 0;
        }
        RequestKey key() {
            // A later appearance cannot replace a queued, targeted disappearance check.
            return new RequestKey(address, restore, associationId, companion() && appearing, session);
        }
    }
    private record RequestKey(String address, boolean restore, int associationId, boolean appearing, long session) {}
    private static final class State {
        final Context context;
        final LinkedHashMap<RequestKey, Request> pending = new LinkedHashMap<>();
        Job active;
        State(Context context) {
            this.context = context;
        }
        void enqueue(Request request) {
            var key = request.key();
            if (pending.containsKey(key)) {
                Request old = pending.put(key, request);
                old.done().run();
                return;
            }
            if (pending.size() >= 16) {
                log(request, "connection.check_skipped", "reason=queue_full");
                request.done().run();
                return;
            }
            pending.put(key, request);
            next();
        }
        void next() {
            while (active == null && !pending.isEmpty()) {
                var first = pending.entrySet().iterator();
                Request request = first.next().getValue();
                first.remove();
                if (!request.current()) {
                    log(request, "connection.request_expired", "reason=expired_or_no_longer_eligible");
                    request.done().run();
                    continue;
                }
                active = new Job(this, request);
                active.begin();
            }
            if (active == null && pending.isEmpty())
                states.remove(context);
        }
        void log(Request r, String stage, String detail) {
            RestoreTrace.event(context, r.done().id, r.source(), stage, detail);
        }
    }
    private static final class Job {
        final State state;
        final Request request;
        BluetoothRuntime.Lease lease;
        volatile boolean valid = true;
        final Runnable timeout = this::timeout;
        Job(State state, Request request) {
            this.state = state;
            this.request = request;
        }
        void timeout() {
            if (!valid)
                return;
            valid = false;
            state.log(
                request, "connection.check_timeout", "awaiting_inflight_call=true replacement_reader=false");
            request.done().run();
            release();
            // Keep the slot occupied until Binder returns.
        }
        void begin() {
            state.log(request, "connection.check_started",
                "device=" + request.address() + " appearing=" + request.appearing()
                    + " restore=" + request.restore());
            try {
                lease = BluetoothRuntime.acquire(state.context, () -> {});
                lease.repository().bind();
                main.postDelayed(timeout, 15_000);
                worker.execute(this::read);
            } catch (RuntimeException | LinkageError e) {
                failed(e);
                finish();
            }
        }
        void read() {
            List<BluetoothRepository.DeviceInfo> found = null;
            Throwable error = null;
            long generation = 0;
            boolean eligible = true;
            var repository = lease.repository();
            String address = request.address();
            try {
                if (request.companion()) {
                    eligible = address != null && address.equals(DevicePresence.resolve(state.context, request.associationId()))
                        && DevicePresence.codecWanted(state.context, address);
                }
                for (int i = 0; eligible && i < 20 && valid && request.current(); i++) {
                    if (!repository.enabled())
                        break;
                    generation = repository.getConnectionGeneration();
                    try {
                        found = repository.devices();
                        boolean ready = address == null || !request.appearing()
                            || found.stream().anyMatch(d -> d.getAddress().equals(address)
                                && !repository.disconnectedHint(d.getAddress()));
                        if (ready || i == 19)
                            break;
                    } catch (SecurityException e) {
                        throw e;
                    } catch (IllegalStateException e) {
                        if (i == 19)
                            throw e;
                    }
                    Thread.sleep(500);
                }
            } catch (Exception | LinkageError e) {
                error = e;
            }
            try {
                if (valid && request.current()) {
                    if (!eligible)
                        state.log(request, "connection.presence_skipped",
                            "reason=association_invalid_or_no_enabled_features");
                    else if (error != null)
                        failed(error);
                    else if (found != null && generation == repository.getConnectionGeneration())
                        dispatch(found, generation);
                    else
                        state.log(request, "connection.check_stale", "reason=connection_generation_changed");
                }
            } catch (RuntimeException | LinkageError e) {
                failed(e);
            } finally {
                main.post(this::finish);
            }
        }
        void dispatch(List<BluetoothRepository.DeviceInfo> observed, long observedGeneration) {
            Context c = state.context;
            String address = request.address();
            if (!StatusNotifications.nearby(c)
                || request.companion() && !DevicePresence.codecWanted(c, address))
                return;
            if (!canDispatch(observedGeneration))
                return;
            var devices = observed.stream()
                .filter(d -> !lease.repository().disconnectedHint(d.getAddress()))
                .collect(java.util.stream.Collectors.toList());
            var store = new ProfileStore(c);
            // A CDM transport fall asks whether A2DP is actually absent, not whether a hint hid it.
            var disconnectEvidence = request.companion() ? observed : devices;
            if (address != null && !request.appearing()
                && disconnectEvidence.stream().noneMatch(d -> d.getAddress().equals(address)))
                store.connection(address, false, () -> canDispatch(observedGeneration));
            if (!canDispatch(observedGeneration))
                return;
            if (StatusNotifications.enabled(c)
                && (request.restore() || request.epoch() == StatusNotifications.generation(c))) {
                if (!devices.isEmpty())
                    BluetoothRuntime.handoff(c);
                StatusNotifications.ensureRunning(c);
            }
            if (devices.isEmpty()) {
                state.log(request, "connection.no_devices", "restore_not_requested=true");
                return;
            }
            if (request.restore() && request.done().canRestore() && store.active()) {
                for (var device : devices) {
                    // Presence can retry a recorded A2DP connection, but observing an online device isn't a new connection.
                    if (request.session() != 0 && !device.getAddress().equals(address))
                        continue;
                    long session = store.pendingRestoreSession(device.getAddress());
                    if (session == 0 || request.session() != 0 && request.session() != session)
                        continue;
                    if (canDispatch(observedGeneration))
                        // Keep the receipt through dispatch, not merely through I/O queue admission.
                        RestoreService
                            .requestCheck(c, device.getAddress(), request.source(), request.done().id, session,
                                request.done().probeVersion, request.done().deadline,
                                () -> canDispatch(observedGeneration))
                            .join();
                }
            }
            state.log(request, "connection.check_ready", "actualCount=" + devices.size());
        }
        boolean canDispatch(long observedGeneration) {
            return valid && request.current() && observedGeneration == lease.repository().getConnectionGeneration();
        }
        void failed(Throwable e) {
            RestoreTrace.failure(state.context, request.done().id, request.source(), "connection.check_failed", e);
            try {
                if (StatusNotifications.enabled(state.context))
                    StatusNotifications.note(
                        state.context, "Connection check failed: " + e.getClass().getSimpleName());
            } catch (RuntimeException ignored) { /* Release the receipt even if tracing fails. */
            }
        }
        void release() {
            if (lease == null)
                return;
            try {
                lease.close();
            } catch (RuntimeException e) {
                RestoreTrace.failure(
                    state.context, request.done().id, request.source(), "bluetooth.release_failed", e);
            }
        }
        void finish() {
            valid = false;
            main.removeCallbacks(timeout);
            release();
            request.done().run();
            if (state.active == this)
                state.active = null;
            state.log(request, "connection.check_finished", "");
            state.next();
        }
    }
    static void requestWithReceipt(Context context, String address, boolean appearing, boolean restore,
        String source, Completion receipt, BooleanSupplier eligible) {
        enqueue(context, address, appearing, restore, source, receipt, -1, 0, eligible);
    }
    static void associated(Context context, int associationId, String address, boolean appearing, Completion receipt,
        long session, BooleanSupplier stillPresent) {
        enqueue(context, address, appearing, true,
            session == 0 ? "companion_presence" : "companion_committed_connection", receipt, associationId, session, stillPresent);
    }
    private static void enqueue(Context context, String address, boolean appearing, boolean restore,
        String source, Completion receipt, int associationId, long session, BooleanSupplier stillPresent) {
        Context app = context.getApplicationContext();
        Request request = new Request(ProfileStore.address(address), appearing, restore, source, receipt,
            StatusNotifications.generation(app), associationId, session, stillPresent);
        main.post(() -> states.computeIfAbsent(app, State::new).enqueue(request));
    }
}

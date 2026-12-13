// SPDX-License-Identifier: MPL-2.0

package com.myuverr.codecobo.platform;

import android.companion.*;
import android.content.*;
import android.os.Build;
import java.util.*;
import java.util.concurrent.*;

/** Observes this app's existing device associations. */
public final class DevicePresence {
    private DevicePresence() {}
    private static final Object LOCK = new Object();
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();
    private static final Map<Context, Sync> syncing = new IdentityHashMap<>();
    private static final class Sync {
        boolean dirty, force;
    }
    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("device_presence", Context.MODE_PRIVATE);
    }
    public static void sync(Context context) {
        sync(context, false);
    }
    public static void sync(Context context, boolean force) {
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            Sync existing = syncing.get(app);
            if (existing != null) {
                existing.dirty = true;
                existing.force |= force;
                return;
            }
            Sync state = new Sync();
            state.force = force;
            syncing.put(app, state);
            worker.execute(() -> {
                while (true) {
                    boolean refresh;
                    synchronized (LOCK) {
                        refresh = state.force;
                        state.force = false;
                        state.dirty = false;
                    }
                    reconcile(app, refresh);
                    synchronized (LOCK) {
                        if (!state.dirty) {
                            syncing.remove(app);
                            return;
                        }
                    }
                }
            });
        }
    }
    record Demand(Boolean codec, Boolean volume) {
        boolean observes() { return Boolean.TRUE.equals(codec) || Boolean.TRUE.equals(volume); }
        boolean unknown() { return codec == null || volume == null; }
    }
    static Demand demand(boolean status, ProfileFacts facts, String address, Boolean volume) {
        return new Demand(publishedCodecDemand(status, facts, address), volume);
    }
    static Boolean publishedCodecDemand(boolean status, ProfileFacts facts, String address) {
        if (status)
            return true;
        if (facts == null)
            return null;
        var profile = facts.profile(address);
        return profile != null && profile.getEnabled() && !facts.getPaused();
    }
    static boolean codecWanted(Context c, String address) {
        if (StatusNotifications.enabled(c))
            return true;
        var profiles = new ProfileStore(c);
        var profile = profiles.get(address);
        return profile != null && profile.getEnabled() && !profiles.paused();
    }
    private record Association(int id, String address) {}

    private static Map<String, Association> records(CompanionDeviceManager manager) {
        if (manager == null)
            throw new IllegalStateException("Companion device service unavailable");
        Map<String, Association> result = new LinkedHashMap<>();
        for (var info : manager.getMyAssociations()) {
            if (!CompanionAssociations.normalAssociation(info) || info.getDeviceMacAddress() == null)
                continue;
            String address = ProfileStore.address(info.getDeviceMacAddress().toString());
            if (address != null)
                result.put(info.getId() + "|" + address, new Association(info.getId(), address));
        }
        return result;
    }
    static String resolve(Context c, int id) {
        try {
            for (var association : records(c.getSystemService(CompanionDeviceManager.class)).values()) {
                if (association.id() == id)
                    return association.address();
            }
        } catch (RuntimeException | LinkageError e) {
            note(c, "Association check failed: " + e.getClass().getSimpleName());
        }
        return null;
    }
    private static void reconcile(Context c, boolean force) {
        var saved = prefs(c);
        Set<String> registered = new HashSet<>(saved.getStringSet("registered", Set.of()));
        String error = "";
        try {
            var manager = c.getSystemService(CompanionDeviceManager.class);
            var records = records(manager);
            registered.retainAll(records.keySet());
            var volume = AbsoluteVolumeControl.presencePreferences(c);
            boolean nearby = StatusNotifications.nearby(c);
            boolean status = StatusNotifications.enabled(c);
            var facts = !records.isEmpty() && nearby && !status ? new ProfileStore(c).presenceFacts() : null;
            for (var entry : records.entrySet()) {
                var association = entry.getValue();
                String key = entry.getKey();
                String address = association.address();
                var demand = demand(status, facts, address, volume == null ? null : volume.contains(address));
                try {
                    if (nearby && demand.observes()) {
                        if (force || !registered.contains(key)) {
                            observe(manager, association, true);
                            registered.add(key);
                            RestoreTrace.event(c, "", "companion_observer",
                                "connection.observation_registered", "id=" + association.id() + " device=" + address);
                        }
                    } else if (!nearby || !demand.unknown()) {
                        observe(manager, association, false);
                        registered.remove(key);
                    }
                } catch (Exception | LinkageError e) {
                    error = "Device presence observation failed: " + e.getClass().getSimpleName() + ": "
                        + e.getMessage();
                    RestoreTrace.failure(c, "", "companion_observer", "connection.observation_failed", e);
                }
            }
            if (!saved.edit().putStringSet("registered", registered).putString("error", error).commit())
                note(c, "Cannot save device presence state");
        } catch (RuntimeException | LinkageError e) {
            note(c, "Device presence observation failed: " + e.getClass().getSimpleName());
        }
    }
    private static void observe(CompanionDeviceManager manager, Association association, boolean start)
        throws Exception {
        if (Build.VERSION.SDK_INT >= 36) {
            Api36.observe(manager, association.id(), start);
        } else if (start) {
            manager.startObservingDevicePresence(association.address());
        } else {
            manager.stopObservingDevicePresence(association.address());
        }
    }
    @androidx.annotation.RequiresApi(36)
    private static final class Api36 {
        static void observe(CompanionDeviceManager manager, int id, boolean start) {
            var request = new ObservingDevicePresenceRequest.Builder().setAssociationId(id).build();
            if (start)
                manager.startObservingDevicePresence(request);
            else
                manager.stopObservingDevicePresence(request);
        }
    }
    private static void note(Context c, String error) {
        prefs(c).edit().putString("error", error).apply();
    }
    public static String describe(Context c) {
        var saved = prefs(c);
        String error = saved.getString("error", "");
        int count = saved.getStringSet("registered", Set.of()).size();
        return "presence_registered_count=" + count
            + " presence_error_text=" + (error.isEmpty() ? "none" : "retained_not_exported");
    }
}

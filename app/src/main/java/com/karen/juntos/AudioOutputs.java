package com.karen.juntos;

import android.annotation.TargetApi;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothClass;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaRoute2Info;
import android.media.MediaRouter2;
import android.media.AudioManager;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioPlaybackConfiguration;
import android.media.RouteDiscoveryPreference;
import android.os.Build;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Actual routing selections, separate from pairing, connection and saved favorites. */
final class AudioOutputs {
    static final class Entry {
        final String id, deviceId, name, detail;
        final boolean selected, known;
        final int icon;
        final int volume, volumeMax;
        final boolean volumeEditable, canToggle;
        final boolean connected;
        Entry(String id, String name, String detail, boolean selected, boolean known, int icon) {
            this(id, name, detail, selected, known, icon, 0, 0, false, false);
        }
        Entry(String id, String name, String detail, boolean selected, boolean known, int icon,
                int volume, int volumeMax, boolean volumeEditable, boolean canToggle) {
            this(id, name, detail, selected, known, icon, volume, volumeMax, volumeEditable, canToggle, true);
        }
        Entry(String id, String name, String detail, boolean selected, boolean known, int icon,
                int volume, int volumeMax, boolean volumeEditable, boolean canToggle, boolean connected) {
            this(id, id, name, detail, selected, known, icon, volume, volumeMax, volumeEditable, canToggle, connected);
        }
        private Entry(String id, String deviceId, String name, String detail, boolean selected, boolean known, int icon,
                int volume, int volumeMax, boolean volumeEditable, boolean canToggle, boolean connected) {
            this.id = id; this.deviceId = deviceId; this.name = name; this.detail = detail;
            this.selected = selected; this.known = known; this.icon = icon;
            this.volume = volume; this.volumeMax = volumeMax;
            this.volumeEditable = volumeEditable; this.canToggle = canToggle;
            this.connected = connected;
        }
    }

    static final class MediaVolume {
        final int level, min, max;
        final boolean editable;

        MediaVolume(int level, int min, int max, boolean editable) {
            this.level = level;
            this.min = min;
            this.max = max;
            this.editable = editable;
        }

        int clamp(int value) { return Math.max(min, Math.min(max, value)); }
        int percent() { return Math.round(100f * level / Math.max(1, max)); }
    }

    private final Context context;
    private final AudioManager audio;
    private final Runnable changed;
    private Backend backend;
    private BluetoothAudioState observedConnections;
    private final SharedPreferences panelPreferences;
    private final OutputVolumeMemory volumeMemory;
    AudioOutputs(Context context, Runnable changed) {
        this.context = context; this.changed = changed;
        audio = context.getSystemService(AudioManager.class);
        panelPreferences = context.getSharedPreferences("output_panel", Context.MODE_PRIVATE);
        volumeMemory = new OutputVolumeMemory(context.getSharedPreferences("output_volumes", Context.MODE_PRIVATE));
    }
    void start() {
        if (Build.VERSION.SDK_INT < 30 || backend != null) return;
        try { backend = new Backend(context, changed); }
        catch (RuntimeException ignored) { backend = null; }
    }
    void stop() {
        try { if (Build.VERSION.SDK_INT >= 30 && backend != null) backend.stop(); }
        catch (RuntimeException ignored) { /* Cleanup must not crash the activity or service. */ }
        backend = null;
    }

    List<Entry> entries(BluetoothAudioState connections) {
        observedConnections = connections;
        List<Entry> entries = connectedEntries(connections);
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (entry.selected && entry.volumeEditable)
                volumeMemory.reconcile(entry.id, entry.volume, System.currentTimeMillis());
            boolean muted = entry.selected && entry.volumeEditable && entry.volume == 0 && volumeMemory.muted(entry.id);
            if (muted) entries.set(i, new Entry(entry.id, entry.deviceId, entry.name, "Silenciado desde Juntos",
                    false, true, entry.icon, 0, entry.volumeMax, false, entry.volumeEditable || entry.canToggle, entry.connected));
            else if (entry.volumeEditable) entries.set(i, new Entry(entry.id, entry.deviceId, entry.name, entry.detail,
                    entry.selected, entry.known, entry.icon, entry.volume, entry.volumeMax, true, true, entry.connected));
        }
        return entries;
    }

    List<Entry> panelEntries(BluetoothAudioState connections) {
        return new OutputPanel(panelPreferences).select(entries(connections));
    }

    private List<Entry> connectedEntries(BluetoothAudioState connections) {
        List<Entry> devices = new ArrayList<>();
        List<BluetoothDevice> connected = connections.connectedDevices();
        if (connected.isEmpty()) return devices;

        MediaOutputSnapshot media = MediaOutputSnapshot.read(context);
        Map<String, String> factoryNames = new LinkedHashMap<>();
        for (BluetoothDevice device : connected) {
            String address = device.getAddress();
            String id = "bt:" + address;
            String name = null, alias = null;
            try {
                name = device.getName();
                if (Build.VERSION.SDK_INT >= 30) alias = device.getAlias();
            } catch (SecurityException ignored) { /* Fall back to the name read so far. */ }
            if (hasName(alias) || hasName(name)) factoryNames.put(id, name);
            String displayName = hasName(alias) ? alias : hasName(name) ? name : "Dispositivo Bluetooth";
            boolean detected = media.includes(address);
            devices.add(new Entry(id, displayName,
                    detected ? "Salida multimedia detectada"
                            : connections.summary(address) + " · selección sin confirmar",
                    detected, detected, deviceIcon(device)));
        }
        if (Build.VERSION.SDK_INT >= 30 && backend != null) {
            try { return mergeConnectedRoutes(devices, factoryNames, backend.entries(connected.size() > 1)); }
            catch (RuntimeException ignored) { /* Profile connections are still known without routes. */ }
        }
        return devices;
    }

    static List<Entry> mergeConnectedRoutes(List<Entry> devices, Map<String, String> factoryNames, List<Entry> routes) {
        // Routes can provide controls, but only Bluetooth profile connections create rows.
        Map<String, List<Entry>> matches = new LinkedHashMap<>();
        for (Entry route : routes) {
            if (!route.connected || !hasName(route.name)) continue;
            Entry match = null;
            for (Entry device : devices) {
                if (!factoryNames.containsKey(device.deviceId)) continue;
                if (!sameName(route.name, device.name) && !sameName(route.name, factoryNames.get(device.deviceId))) continue;
                if (match != null) { match = null; break; }
                match = device;
            }
            if (match != null) matches.computeIfAbsent(match.deviceId, key -> new ArrayList<>()).add(route);
        }
        List<Entry> result = new ArrayList<>(devices.size());
        for (Entry device : devices) {
            List<Entry> deviceRoutes = matches.get(device.deviceId);
            if (deviceRoutes == null || deviceRoutes.size() != 1) {
                result.add(device);
                continue;
            }
            Entry route = deviceRoutes.get(0);
            if (!route.known && !route.canToggle) {
                result.add(device);
                continue;
            }
            int icon = device.icon == R.drawable.ic_bluetooth ? route.icon : device.icon;
            result.add(new Entry(route.id, device.deviceId, device.name, route.detail, route.selected, route.known,
                    icon, route.volume, route.volumeMax, route.volumeEditable, route.canToggle, true));
        }
        return result;
    }

    private static boolean hasName(String name) { return name != null && !name.trim().isEmpty(); }

    private static boolean sameName(String first, String second) {
        return hasName(second) && first.trim().equalsIgnoreCase(second.trim());
    }
    MediaVolume mediaVolume(BluetoothAudioState connections) {
        if (connections.connectedDevices().isEmpty()) return new MediaVolume(0, 0, 1, false);
        int min = Build.VERSION.SDK_INT >= 28 ? audio.getStreamMinVolume(AudioManager.STREAM_MUSIC) : 0;
        int max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int level = audio.getStreamVolume(AudioManager.STREAM_MUSIC);
        return new MediaVolume(level, min, max, max > min && !audio.isVolumeFixed() && audio.getMode() == AudioManager.MODE_NORMAL);
    }

    boolean setMediaVolume(BluetoothAudioState connections, int level) {
        // Only explicit controls call this method. Refresh before writing in case the
        // last Bluetooth device disconnected while the user was interacting with a control.
        connections.refresh();
        MediaVolume current = mediaVolume(connections);
        if (!current.editable) return false;
        int target = current.clamp(level);
        if (target == current.level) return true;
        try {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
            return audio.getStreamVolume(AudioManager.STREAM_MUSIC) == target;
        } catch (SecurityException ex) { return false; }
    }

    private static int deviceIcon(BluetoothDevice device) {
            try {
                BluetoothClass info = device.getBluetoothClass();
                if (info == null) return R.drawable.ic_bluetooth;
                switch (info.getDeviceClass()) {
                    case BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET:
                    case BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE:
                    case BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES: return R.drawable.ic_headphones;
                    case BluetoothClass.Device.AUDIO_VIDEO_LOUDSPEAKER:
                    case BluetoothClass.Device.AUDIO_VIDEO_HIFI_AUDIO:
                    case BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO: return R.drawable.ic_speaker;
                    case BluetoothClass.Device.AUDIO_VIDEO_VIDEO_DISPLAY_AND_LOUDSPEAKER:
                    case BluetoothClass.Device.AUDIO_VIDEO_VIDEO_MONITOR: return R.drawable.ic_tv;
                }
                if (info.getMajorDeviceClass() == BluetoothClass.Device.Major.WEARABLE) return R.drawable.ic_watch;
            } catch (SecurityException ignored) { }
            return R.drawable.ic_bluetooth;
    }

    boolean requestToggle(String routeId) {
        if (Build.VERSION.SDK_INT < 30 || backend == null || routeId == null) return false;
        try {
            // A sole controllable output can be silenced without disconnecting it.
            // A grouped session is never muted as if it were one physical member.
            Entry entry = currentEntry(routeId);
            if (entry == null) return false;
            if (entry.selected && entry.volumeEditable) {
                long now = System.currentTimeMillis();
                volumeMemory.reconcile(routeId, entry.volume, now);
                if (volumeMemory.pending(routeId, now)) return false;
                boolean mute = !volumeMemory.muted(routeId);
                int target = mute ? 0 : volumeMemory.restoredVolume(routeId, entry.volumeMax, entry.volume);
                if (mute) volumeMemory.remember(routeId, entry.volume, entry.volumeMax);
                volumeMemory.requestMute(routeId, mute, target, now);
                if (!setMediaVolume(observedConnections, target)) { volumeMemory.cancelRequest(routeId); return false; }
                Entry actual = currentEntry(routeId);
                if (actual != null) volumeMemory.reconcile(routeId, actual.volume, now);
                changed.run();
                return true;
            }
            return entry.canToggle && backend.requestToggle(routeId);
        }
        catch (RuntimeException ignored) { return false; }
    }

    private Entry currentEntry(String routeId) {
        if (observedConnections == null) return null;
        observedConnections.refresh();
        for (Entry entry : connectedEntries(observedConnections))
            if (entry.id.equals(routeId)) return entry;
        return null;
    }

    String diagnostic(BluetoothAudioState connections) {
        MediaOutputSnapshot media = MediaOutputSnapshot.read(context);
        String routing = "Controlador de rutas no disponible";
        if (Build.VERSION.SDK_INT >= 30 && backend != null) {
            try { routing = backend.diagnostic(); }
            catch (RuntimeException ignored) { routing = "No se pudo consultar el controlador"; }
        }
        return "Juntos " + BuildConfig.VERSION_NAME + "\n" + Build.MANUFACTURER + " " + Build.MODEL
                + "\nAndroid " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
                + "\nEquipos Bluetooth de audio conectados: " + connections.connectedDevices().size()
                + "\n" + routing + "\nSalidas multimedia previstas: " + media.outputCount
                + "\nIdentidades Bluetooth expuestas: " + media.bluetoothAddresses.size() + "\n" + media.status
                + "\n\nLas salidas previstas no confirman que se esté reproduciendo audio."
                + "\nUna casilla con guion significa que no se puede confirmar su selección."
                + "\nNo se incluyen nombres de dispositivos ni direcciones Bluetooth en este informe.";
    }

    @TargetApi(30)
    private static final class Backend {
        final MediaRouter2 router;
        final AudioManager audio;
        final MediaRouter2.ControllerCallback controllerCallback;
        final MediaRouter2.RouteCallback routeCallback;
        final AudioDeviceCallback deviceCallback;
        final AudioManager.AudioPlaybackCallback playbackCallback;
        Backend(Context context, Runnable changed) {
            router = MediaRouter2.getInstance(context);
            audio = context.getSystemService(AudioManager.class);
            controllerCallback = new MediaRouter2.ControllerCallback() {
                @Override public void onControllerUpdated(MediaRouter2.RoutingController controller) { changed.run(); }
            };
            routeCallback = new MediaRouter2.RouteCallback() {
                @Override public void onRoutesUpdated(List<MediaRoute2Info> routes) { changed.run(); }
            };
            router.registerControllerCallback(context.getMainExecutor(), controllerCallback);
            try {
                router.registerRouteCallback(context.getMainExecutor(), routeCallback,
                        new RouteDiscoveryPreference.Builder(Collections.singletonList(MediaRoute2Info.FEATURE_LIVE_AUDIO), false).build());
            } catch (RuntimeException ex) {
                router.unregisterControllerCallback(controllerCallback); throw ex;
            }
            deviceCallback = new AudioDeviceCallback() {
                @Override public void onAudioDevicesAdded(AudioDeviceInfo[] devices) { changed.run(); }
                @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] devices) { changed.run(); }
            };
            playbackCallback = new AudioManager.AudioPlaybackCallback() {
                @Override public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configurations) { changed.run(); }
            };
            try {
                audio.registerAudioDeviceCallback(deviceCallback, new android.os.Handler(android.os.Looper.getMainLooper()));
                audio.registerAudioPlaybackCallback(playbackCallback, new android.os.Handler(android.os.Looper.getMainLooper()));
            } catch (RuntimeException ex) {
                audio.unregisterAudioDeviceCallback(deviceCallback);
                router.unregisterRouteCallback(routeCallback);
                router.unregisterControllerCallback(controllerCallback);
                throw ex;
            }
        }
        List<Entry> entries(boolean multipleBluetoothConnections) {
            MediaRouter2.RoutingController controller = router.getSystemController();
            List<MediaRoute2Info> selected = controller.getSelectedRoutes();
            Map<String, MediaRoute2Info> routes = new LinkedHashMap<>();
            for (MediaRoute2Info route : selected) routes.put(route.getId(), route);
            for (MediaRoute2Info route : controller.getSelectableRoutes()) routes.put(route.getId(), route);
            if (Build.VERSION.SDK_INT >= 35) {
                for (MediaRoute2Info route : controller.getTransferableRoutes()) routes.put(route.getId(), route);
            } else {
                for (MediaRoute2Info route : router.getRoutes()) if (route.isSystemRoute()) routes.put(route.getId(), route);
            }
            List<Entry> result = new ArrayList<>();
            for (MediaRoute2Info route : routes.values()) {
                if (!route.isSystemRoute()) continue;
                boolean isSelected = contains(selected, route.getId());
                int icon = R.drawable.ic_bluetooth;
                if (Build.VERSION.SDK_INT >= 34) {
                    switch (route.getType()) {
                        case MediaRoute2Info.TYPE_BLUETOOTH_A2DP:
                        case MediaRoute2Info.TYPE_UNKNOWN: break;
                        case MediaRoute2Info.TYPE_BLE_HEADSET:
                        case MediaRoute2Info.TYPE_HEARING_AID: icon = R.drawable.ic_headphones; break;
                        default: continue;
                    }
                }
                boolean canToggle = contains(isSelected ? controller.getDeselectableRoutes() : controller.getSelectableRoutes(), route.getId());
                // A single public system route can conceal duplicated OEM outputs. Do not
                // represent it as an exclusive physical selection or individual volume.
                boolean uncertain = multipleBluetoothConnections && !canToggle;
                boolean localVolume = !multipleBluetoothConnections && selected.size() == 1 && isSelected;
                result.add(new Entry(route.getId(), route.getName().toString(),
                        uncertain ? "Selección individual sin confirmar" : isSelected ? "Ruta indicada por Android" : canToggle ? "Disponible · marca la casilla para elegir" : "Selección directa no disponible en este celular",
                        !uncertain && isSelected, !uncertain, icon,
                        localVolume ? audio.getStreamVolume(AudioManager.STREAM_MUSIC) : route.getVolume(),
                        localVolume ? audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : route.getVolumeMax(),
                        localVolume && !audio.isVolumeFixed(),
                        canToggle, isSelected || contains(controller.getSelectableRoutes(), route.getId())
                                || route.getConnectionState() == MediaRoute2Info.CONNECTION_STATE_CONNECTED));
            }
            return result;
        }
        String diagnostic() {
            MediaRouter2.RoutingController controller = router.getSystemController();
            return "Rutas indicadas: " + controller.getSelectedRoutes().size()
                    + "\nSe pueden añadir: " + controller.getSelectableRoutes().size()
                    + "\nSe pueden quitar: " + controller.getDeselectableRoutes().size();
        }
        boolean requestToggle(String routeId) {
            MediaRouter2.RoutingController controller = router.getSystemController();
            boolean selected = contains(controller.getSelectedRoutes(), routeId);
            List<MediaRoute2Info> allowed = selected ? controller.getDeselectableRoutes() : controller.getSelectableRoutes();
            for (MediaRoute2Info route : allowed) {
                if (!route.getId().equals(routeId)) continue;
                if (selected) controller.deselectRoute(route); else controller.selectRoute(route);
                return true;
            }
            // Transfer can replace other outputs. Do not use it to pretend to add a second output.
            return false;
        }
        static boolean contains(List<MediaRoute2Info> routes, String id) {
            for (MediaRoute2Info route : routes) if (route.getId().equals(id)) return true;
            return false;
        }
        void stop() {
            audio.unregisterAudioDeviceCallback(deviceCallback);
            audio.unregisterAudioPlaybackCallback(playbackCallback);
            router.unregisterControllerCallback(controllerCallback);
            router.unregisterRouteCallback(routeCallback);
        }
    }
}

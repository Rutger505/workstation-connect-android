package com.rutger.workstationconnect;

import com.rutger.workstationconnect.IClipWatchCallback;
import com.rutger.workstationconnect.IScreenCallback;

// Runs inside the Shizuku UserService (shell uid). Results are human-readable; "OK" prefix = success.
interface ITetherControl {
    // Wi-Fi hotspot (TetheringManager.TETHERING_WIFI)
    String startHotspot() = 1;
    String stopHotspot() = 2;
    String whoami() = 3;
    // Runs a command as the shell uid (pm grant, appops). Returns exit code + output.
    String shell(String command) = 4;
    // AppLog lines buffered in this process since the last call ("\n"-joined), forwarded into the app's log.
    String takeLog() = 5;
    // Clipboard watcher (logcat for ClipboardService denials of packageName, restarted with backoff), events to callback.
    // Already running: only the callback is replaced. Stops when the callback's process dies.
    String startClipWatch(String packageName, IClipWatchCallback callback) = 6;
    // scrcpy spike (ScrcpyServer): copies scrcpy-server.jar out of apkPath, runs it as shell uid, reads its socket.
    // Full test (blocks ~windowMs + startup), returns the verdict line.
    String scrcpySpike(String apkPath, long windowMs) = 7;
    // Server only, for the app-process connect test: "OK scid=… socket=<name>" / "FAIL …"; stop returns exit + output tail.
    String scrcpyStart(String apkPath) = 8;
    String scrcpyStop() = 9;
    // Screen session (scrcpy/ScreenHost): TCP listener for one laptop, auth with key, relays scrcpy-server.
    // "OK port=<n>" / "FAIL …". Replaces a running session. key never logged.
    String screenOpen(int session, in byte[] key, IScreenCallback callback) = 10;
    String screenClose(String reason) = 11;
    // Disconnects the Bluetooth device "AA:BB:CC:DD:EE:FF" from the phone (laptop wants to connect it).
    // "OK released" / "OK not-connected" / "FAIL <reason>". Blocks up to ~4 s.
    String btRelease(String mac) = 12;
    // Starts connecting the bonded Bluetooth device "AA:BB:CC:DD:EE:FF" on all its profiles, doesn't wait for the
    // result (profile broadcasts tell). "OK connecting" / "FAIL <reason>".
    String btConnect(String mac) = 13;
    void destroy() = 16777114; // Shizuku's reserved destroy transaction
}

package com.rutger.workstationconnect;

// App side of the clipboard watcher in the Shizuku helper (ITetherControl.startClipWatch). Called from the helper process.
oneway interface IClipWatchCallback {
    // ClipboardService denied the app a clipboard read (= the phone copied something): run upstream's floating read.
    void onClipboardAccess() = 1;
    // The helper logged something: pull it via ITetherControl.takeLog.
    void onLog() = 2;
}

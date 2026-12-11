package com.rutger.workstationconnect;

// App side of a screen session in the Shizuku helper (ITetherControl.screenOpen). Called from the helper process.
oneway interface IScreenCallback {
    // The helper logged something: pull it via ITetherControl.takeLog.
    void onLog() = 1;
    // The session ended (first reason wins); the listener is closed.
    void onEnded(int session, String reason) = 2;
}

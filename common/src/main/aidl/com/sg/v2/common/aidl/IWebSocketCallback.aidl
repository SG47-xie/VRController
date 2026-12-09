package com.sg.v2.common.aidl;

interface IWebSocketCallback {
    void onConnected();
    void onDisconnected(String reason);
    void onMessage(String message);
    void onError(String error);
}

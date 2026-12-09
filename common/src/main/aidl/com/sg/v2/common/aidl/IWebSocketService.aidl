package com.sg.v2.common.aidl;

import com.sg.v2.common.aidl.IWebSocketCallback;

interface IWebSocketService {
    void registerCallback(IWebSocketCallback cb);
    void unregisterCallback(IWebSocketCallback cb);
    boolean isConnected();
    void sendMessage(String message);
    void reconnect();
    void stopService();
}

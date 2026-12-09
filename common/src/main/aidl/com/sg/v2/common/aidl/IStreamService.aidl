package com.sg.v2.common.aidl;

import com.sg.v2.common.aidl.IStreamCallback;

interface IStreamService {
    void registerCallback(IStreamCallback cb);
    void unregisterCallback(IStreamCallback cb);
    int getState();
    boolean start(int mode);
    boolean restart(int mode);
    void stop();
    void setStreamUrl(String url);
}

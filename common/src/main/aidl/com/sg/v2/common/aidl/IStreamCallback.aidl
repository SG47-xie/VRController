package com.sg.v2.common.aidl;

interface IStreamCallback {
    void onStateChanged(int state, String message);
    void onError(String error);
}

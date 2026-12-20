package org.sonicroute.platform;

interface IPrivilegedInput {
    void destroy() = 16777114;
    boolean probe() = 1;
    oneway void injectTouch(int action, int pointerId, float x, float y, float pressure, int buttons) = 2;
    oneway void injectScroll(float x, float y, float hScroll, float vScroll) = 3;
    oneway void injectKey(int action, int keyCode, int repeat, int metaState) = 4;
    oneway void injectNav(int navCode) = 5;
    oneway void injectText(String text, int flags) = 6;
    oneway void resetAll() = 7;
    boolean lastInjectionDenied() = 8;
    oneway void injectTouchV2(int action, int pointerId, float x, float y, float pressure, int actionButton, int buttons, boolean isMouse) = 9;
    oneway void injectScrollV2(float x, float y, float hScroll, float vScroll, int buttons) = 10;
}

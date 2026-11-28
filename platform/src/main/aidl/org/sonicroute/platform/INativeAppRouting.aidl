package org.sonicroute.platform;
import org.sonicroute.platform.INativeAppRouteObserver;

interface INativeAppRouting {
    void destroy() = 16777114;
    oneway void applyRoute(String packageName, int expectedAppUid, String expectedSigner, int targetDeviceId, int expectedType, String expectedAddress, INativeAppRouteObserver observer) = 1;
    oneway void restoreRoute(INativeAppRouteObserver observer) = 2;
    oneway void readOutput(String packageName, int expectedAppUid, String expectedSigner, INativeAppRouteObserver observer) = 3;
    oneway void applyCopyRoute(String packageName, int expectedAppUid, String expectedSigner, int targetDeviceId, int expectedType, String expectedAddress, INativeAppRouteObserver observer) = 4;
    oneway void setCopyGain(String packageName, int targetDeviceId, long requestId, int percent, INativeAppRouteObserver observer) = 5;
    oneway void applyCopyRoutes(String packageName, int expectedAppUid, String expectedSigner, in int[] targetDeviceIds, in int[] expectedTypes, in String[] expectedAddresses, INativeAppRouteObserver observer) = 6;
}

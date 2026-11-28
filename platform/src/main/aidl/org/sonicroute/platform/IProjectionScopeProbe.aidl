package org.sonicroute.platform;

interface IProjectionScopeProbe {
    void destroy() = 16777114;
    boolean observe(IBinder ownGrant, IBinder ownerLifetime) = 1;
    int readScope(int virtualDisplayId) = 2;
}

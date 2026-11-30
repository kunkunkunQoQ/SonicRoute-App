package org.sonicroute.platform

import android.os.SystemClock
import org.sonicroute.core.CompatibilityEventLog

internal val compatibilityEvents = CompatibilityEventLog { SystemClock.elapsedRealtime() / 1000 }

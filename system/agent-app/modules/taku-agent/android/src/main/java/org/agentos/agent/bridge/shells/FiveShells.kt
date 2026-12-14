package org.agentos.agent.bridge.shells

import org.agentos.agent.bridge.livehosts.LiveSurfaceGate
import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.facebook.react.ReactApplication
import java.io.File
import org.agentos.agent.bridge.hotbundle.HotBundleRuntime

/**
 * Opt-in switches, the same file-flag policy as `MinusOneSurfaceFlag`: everything is off by default and
 * nothing in `bridge/shells` runs. On a development build:
 *
 * ```
 * adb shell run-as org.agentos.agent touch files/five_shell_pool          # the pool itself
 * adb shell run-as org.agentos.agent touch files/shell_desktop_capsule    # then each shell (OsShell.flagFile)
 * ```
 *
 * and restart the app; delete a file to switch back. The -1 page keeps its existing `minus_one_surface`
 * flag and follows the live desktop. Its owner still checks the desktop breaker before mounting. `adb shell run-as org.agentos.agent ls files` reads the
 * switches; `TakuAgent.hotBundleStatus().fiveShells` reads the pool's live state.
 */
object FiveShellFlags {
  const val POOL_FILE = "five_shell_pool"

  fun poolEnabled(exists: (String) -> Boolean): Boolean = exists(POOL_FILE)

  fun shellEnabled(shell: OsShell, exists: (String) -> Boolean): Boolean =
    poolEnabled(exists) && (exists(shell.flagFile) || shell == OsShell.MINUS_ONE && exists(LiveSurfaceGate.MASTER_FLAG))

  fun files(context: Context): (String) -> Boolean = { name -> runCatching { File(context.filesDir, name).exists() }.getOrDefault(false) }

  fun shellEnabled(context: Context, shell: OsShell): Boolean = shellEnabled(shell, files(context))
}

/**
 * Process-wide home of the one [FiveShellSurfacePool]. Installed from `HotBundleRuntime.install` only
 * when [FiveShellFlags.POOL_FILE] exists; it then becomes the hot cut's surface controller and listener,
 * on the same [HotBundleRuntime.surfaces] registry. Shell owners (the surface broker, Taku Home) look it
 * up here and register; while it is null they behave exactly as before.
 */
object FiveShells {
  private const val TAG = "FiveShells"

  @Volatile var pool: FiveShellSurfacePool? = null
    private set

  @Synchronized
  fun install(application: Application) {
    if (pool != null || !FiveShellFlags.poolEnabled(FiveShellFlags.files(application))) return
    val main = Handler(Looper.getMainLooper())
    val created = FiveShellSurfacePool(
      HotBundleRuntime.surfaces,
      reactHost = { (application as? ReactApplication)?.reactHost },
      dispatch = { task -> main.post(task) },
      log = { Log.i(TAG, it) },
    )
    pool = created
    HotBundleRuntime.surfaceController = created
    HotBundleRuntime.cutListener = created
    Log.i(TAG, "five-shell pool installed on the application ReactHost")
  }

  /** The pool, when it is installed and [shell]'s own switch is on. */
  fun poolFor(context: Context, shell: OsShell): FiveShellSurfacePool? =
    pool?.takeIf { FiveShellFlags.shellEnabled(context, shell) }
}

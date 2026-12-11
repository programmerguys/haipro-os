package org.agentos.agent.bridge.livehosts.sysapps

import java.io.File
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * The live Files page's read-only window onto storage, native side (src/liveapps/filePolicy.ts is the JS side and
 * refuses first; this is the boundary that counts). JS names one of [ROOTS] and a relative path; this:
 *
 * 1. re-runs the same textual checks ([check]: no absolute paths, `~`, drive letters, schemes, backslashes, control
 *    characters, percent signs, `.`/`..` or dot-lookalike segments, sensitive names, over-long or over-deep paths);
 * 2. resolves the directory and compares *canonical* paths, so a symlink anywhere on the way that leads outside the
 *    root is refused ([list] → `PATH_TRAVERSAL`);
 * 3. lists without following entries out of the root: an entry whose canonical path leaves the root (a symlink to
 *    `/data`, say) and every sensitive name is left out, never shown.
 *
 * Nothing here opens, reads, writes, moves or deletes a file. Pure apart from the listing itself.
 */
object SysFilePolicy {
  /** FILE_ROOTS in filePolicy.ts. */
  val ROOTS = listOf("workspace", "documents", "downloads", "pictures")
  const val PATH_MAX_LENGTH = 512
  const val PATH_MAX_DEPTH = 16
  const val LIST_MAX_ENTRIES = 500

  private val SENSITIVE_NAMES = setOf(
    ".ssh", ".gnupg", ".gpg", ".aws", ".azure", ".kube", ".docker", ".config", ".android", ".git", ".npmrc", ".netrc", ".pgpass",
    ".env", "auth.json", "credentials", "credentials.json", "secrets", "secrets.json", "id_rsa", "id_ed25519", "id_ecdsa",
    "shared_prefs", "databases", "keystore", "keychain", "wallet", "cookies", "login data",
  )
  private val SENSITIVE_SUFFIXES = listOf(".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".pk8", ".kdbx", ".ovpn", ".env")

  sealed interface Check {
    data class Ok(val segments: List<String>) : Check { val path: String get() = segments.joinToString("/") }
    data class Refused(val error: String) : Check
  }

  fun isSensitiveName(name: String): Boolean {
    val lower = name.lowercase()
    return lower in SENSITIVE_NAMES || lower.startsWith(".env.") || SENSITIVE_SUFFIXES.any { lower.endsWith(it) }
  }

  /** checkRelativePath in filePolicy.ts, rule for rule. Rejects, never "cleans up". */
  fun check(raw: String?): Check {
    if (raw == null) return Check.Refused("PATH_INVALID")
    if (raw.length > PATH_MAX_LENGTH) return Check.Refused("PATH_TOO_LONG")
    if (raw == "" || raw == "/") return Check.Ok(emptyList())
    if (raw.any { it.code < 0x20 || it.code == 0x7f || it == '\\' }) return Check.Refused("PATH_INVALID")
    if ('%' in raw) return Check.Refused("PATH_INVALID")
    if (raw.startsWith("/") || raw.startsWith("~") || Regex("^[a-zA-Z]:").containsMatchIn(raw) ||
      Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(raw)) return Check.Refused("PATH_TRAVERSAL")
    val parts = raw.split("/")
    val segments = if (parts.last().isEmpty()) parts.dropLast(1) else parts
    if (segments.size > PATH_MAX_DEPTH) return Check.Refused("PATH_TOO_LONG")
    for (segment in segments) {
      if (segment.isEmpty()) return Check.Refused("PATH_INVALID")
      val folded = segment.replace('．', '.').replace('․', '.')
      if (folded.trim().isNotEmpty() && folded.trim().all { it == '.' }) return Check.Refused("PATH_TRAVERSAL")
      if (isSensitiveName(folded)) return Check.Refused("PATH_SENSITIVE")
    }
    return Check.Ok(segments)
  }

  /** True when [child] (canonical) is [root] (canonical) or inside it. */
  fun inside(root: File, child: File): Boolean =
    child.path == root.path || child.path.startsWith(root.path.trimEnd(File.separatorChar) + File.separatorChar)

  /**
   * Lists [relative] under [rootDir] → `{ok:true, entries:[{name, kind, size, modified}]}` (directories first) or
   * `{ok:false, error}`. A missing root lists as empty (nothing saved there yet).
   */
  fun list(rootDir: File?, relative: String?): JSONObject {
    val check = check(relative)
    if (check is Check.Refused) return error(check.error)
    val segments = (check as Check.Ok).segments
    if (rootDir == null) return error("ROOT_UNAVAILABLE")
    return try {
      if (segments.isEmpty() && !rootDir.exists()) return JSONObject().put("ok", true).put("entries", JSONArray())
      val root = rootDir.canonicalFile
      var target = root
      for (segment in segments) target = File(target, segment)
      target = target.canonicalFile
      if (!inside(root, target)) return error("PATH_TRAVERSAL")
      if (!target.exists()) return error("NOT_FOUND")
      if (!target.isDirectory) return error("NOT_A_DIRECTORY")
      val children = target.listFiles() ?: return error("NO_ACCESS")
      val entries = children.asSequence()
        .filter { child -> visible(root, child) }
        .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
        .take(LIST_MAX_ENTRIES)
        .map { child ->
          JSONObject().put("name", child.name).put("kind", if (child.isDirectory) "dir" else "file")
            .put("size", if (child.isDirectory) 0L else child.length()).put("modified", child.lastModified())
        }.toList()
      JSONObject().put("ok", true).put("entries", JSONArray(entries))
    } catch (_: IOException) {
      error("LIST_FAILED")
    } catch (_: SecurityException) {
      error("NO_ACCESS")
    }
  }

  private fun visible(root: File, child: File): Boolean {
    val name = child.name
    if (name.isEmpty() || name.all { it == '.' } || isSensitiveName(name) || name.any { it.code < 0x20 }) return false
    // A symlink (or bind mount) leading out of the root is never shown, so it can never be entered.
    return try { inside(root, child.canonicalFile) } catch (_: IOException) { false } catch (_: SecurityException) { false }
  }

  private fun error(code: String) = JSONObject().put("ok", false).put("error", code)
}

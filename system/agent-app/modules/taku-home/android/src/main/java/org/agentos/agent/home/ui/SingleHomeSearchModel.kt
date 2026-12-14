package org.agentos.agent.home.ui

import java.text.Normalizer
import java.util.Locale
import org.agentos.agent.home.apps.LaunchableApp

/** Caller projects only currently authorized titles and display details, never the underlying documents. */
internal data class HomeSearchItem(val id: String, val title: String, val detail: String = "")

private fun fold(text: String) = Normalizer.normalize(text.trim(), Normalizer.Form.NFKC).lowercase(Locale.ROOT)

/** Exact and leading labels first, then substrings, then metadata. Keep the source's order for ties. */
private fun <T> localMatches(items: List<T>, query: String, title: (T) -> String, detail: (T) -> String): List<T> {
  val needle = fold(query)
  if (needle.isEmpty()) return items
  val terms = needle.split(Regex("\\s+"))
  return items.mapNotNull { item ->
    val text = fold(title(item))
    val score = when {
      text == needle -> 0
      text.startsWith(needle) -> 1
      needle in text -> 2
      else -> {
        val meta = fold(detail(item))
        if (!terms.all { it in text || it in meta }) return@mapNotNull null
        3
      }
    }
    score to item
  }.sortedBy { it.first }.map { it.second }
}

/** AppCatalog already restricts entries to launchable activities in the owner's profile. */
internal fun singleHomeApps(
  apps: List<LaunchableApp>,
  hidden: Set<String>,
  query: String = "",
): List<LaunchableApp> = localMatches(
  apps.filterNot { it.key in hidden }.distinctBy { it.key },
  query, { it.label }, { it.packageName },
)

internal fun singleHomeMatches(kept: List<HomeSearchItem>, query: String): List<HomeSearchItem> =
  localMatches(kept.distinctBy { it.id }, query, { it.title }, { it.detail })

/** Resolve saved keys against the already filtered catalog before applying the presentation limit. */
internal fun singleHomeOrderedApps(
  apps: List<LaunchableApp>, keys: List<String>, limit: Int = 4,
): List<LaunchableApp> {
  val byKey = apps.associateBy { it.key }
  return keys.distinct().mapNotNull { byKey[it] }.take(limit)
}

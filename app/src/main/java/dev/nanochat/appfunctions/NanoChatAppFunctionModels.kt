package dev.nanochat.appfunctions

import androidx.appfunctions.AppFunctionSerializable

/** Summary of a NanoChat conversation matching a search query or recent list. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ConversationMatch(
    /** Unique database identifier of the conversation. */
    val conversationId: Long,
    /** Title of the conversation. */
    val title: String,
    /** Short preview snippet from the latest message in the conversation. */
    val preview: String,
    /** Epoch timestamp in milliseconds when the conversation was last updated. */
    val updatedAt: Long,
)

/** Result returned by searching or listing NanoChat conversations. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class ConversationSearchResponse(
    /** True when NanoChat biometric lock is enabled and private conversation access is blocked. */
    val locked: Boolean,
    /** Matching conversations ordered by recency (empty when locked or no matches). */
    val matches: List<ConversationMatch>,
    /** Human-readable status or error message describing the search outcome. */
    val message: String,
)

/** Metadata summary of a user-saved offline mini-app. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class SavedMiniAppSummary(
    /** Unique identifier of the saved mini-app. */
    val id: String,
    /** Display title of the saved mini-app. */
    val title: String,
    /** Epoch timestamp in milliseconds when the saved mini-app was last updated. */
    val updatedAt: Long,
)

/** Result returned by listing user-saved offline mini-apps. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class SavedMiniAppListResponse(
    /** True when NanoChat biometric lock is enabled and private mini-app listing is blocked. */
    val locked: Boolean,
    /** Saved mini-apps ordered by last updated time descending (empty when locked or none). */
    val apps: List<SavedMiniAppSummary>,
    /** Human-readable status or error message describing the listing outcome. */
    val message: String,
)

/** Single search match from the on-device offline Wikipedia database. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class WikiMatch(
    /** Canonical title of the matching Wikipedia article. */
    val title: String,
    /** Short plain-text excerpt snippet highlighting the match. */
    val snippet: String,
)

/** Result returned by searching the offline English Wikipedia database. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class WikiSearchResponse(
    /** True when an offline Wikipedia database is installed and ready to query. */
    val available: Boolean,
    /** Matching offline Wikipedia articles up to the requested limit. */
    val matches: List<WikiMatch>,
    /** Human-readable status, validation, or error message. */
    val message: String,
)

/** Result returned by reading an excerpt of an offline English Wikipedia article. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class WikiArticleResponse(
    /** True when an offline Wikipedia database is installed and ready to query. */
    val available: Boolean,
    /** True when the requested article title was found in the offline database. */
    val found: Boolean,
    /** Resolved canonical title of the article, or empty if not found. */
    val title: String,
    /** Clamped plain-text excerpt from the start of the article. */
    val excerpt: String,
    /** Human-readable status, validation, or error message. */
    val message: String,
)

/** Result returned by asking NanoChat a single-turn question on-device. */
@AppFunctionSerializable(isDescribedByKDoc = true)
data class AskNanoResponse(
    /** True when NanoChat biometric lock is enabled and on-device chat is blocked. */
    val locked: Boolean,
    /** True when Gemini Nano generated a non-empty reply successfully. */
    val success: Boolean,
    /** Clamped reply text produced by Gemini Nano, or empty on failure/lock. */
    val reply: String,
    /** Error or lock reason when success is false, otherwise empty. */
    val error: String,
)

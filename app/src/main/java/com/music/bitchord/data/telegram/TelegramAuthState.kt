package com.music.bitchord.data.telegram

/**
 * Where Telegram sign-in stands, as the sign-in screen reads it.
 *
 * The steps follow TDLib's authorization state machine, in order:
 * [WaitingApiCredentials] (api_id + api_hash from my.telegram.org) →
 * [WaitingPhone] → [WaitingCode] → [WaitingPassword] (two-step verification,
 * only when the account has one) → [Ready].
 *
 * An [Error] keeps the form of the step that failed, so the listener can fix
 * the input and retry instead of being dropped back to the start — the screen
 * only moves its form on a non-error state.
 */
sealed interface TelegramAuthState {
    /** Nothing started yet — no credentials stored, no client running. */
    data object Idle : TelegramAuthState

    /** No api_id/api_hash stored yet; the listener has to create them first. */
    data object WaitingApiCredentials : TelegramAuthState

    /** TDLib is waiting for the account's phone number. */
    data object WaitingPhone : TelegramAuthState

    /** TDLib is waiting for the login code Telegram sent. */
    data object WaitingCode : TelegramAuthState

    /** The account has two-step verification; TDLib wants its password. */
    data object WaitingPassword : TelegramAuthState

    /** Signed in. The session persists in TDLib's files dir across launches. */
    data object Ready : TelegramAuthState

    /** The last step failed; [message] is what TDLib said, safe to show. */
    data class Error(val message: String) : TelegramAuthState
}

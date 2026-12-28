# 🍒 Cherrygram (pStrikeZ Mod)

A personal fork of [Cherrygram](https://github.com/arsLan4k1390/Cherrygram) (based on the open-source `main_Reproducible_Builds` branch) with independent quality-of-life modules ported from [AyuGram (pStrikeZ Mod)](https://github.com/pStrikeZ/AyuGramDesktop) and a GitHub Actions Standalone APK build pipeline.

## Features

### pStrikeZ Mod Additions

- **Account Relay** (`Cherrygram Preferences -> pStrikeZ Mod -> Account Relay`)
  - Decentralized multi-account relay across all supergroups (including channel comment sections) and signed broadcast channels — no fixed main/alt binding required, with an `Excluded Accounts` picker to opt out specific logged-in accounts.
  - Relays text, media, stickers (resolving sticker set `short_name`), GIFs / documents / photos (with automatic download and cross-account re-upload fallback), voice/video notes, albums, edits, deletes, reactions (with optimistic sender-account avatars and `chosen` highlights), bot inline callback buttons (such as anonymous-admin `Prove Identity`), sender-account read receipts (`✓✓` and `Seen by` participants), in-chat swipe/double-tap/context-menu replies, and typing suppression.
  - Unified persistent Send-As switcher merges all eligible logged-in accounts (preserving individual avatars/names for multiple anonymous admins and filtering alt channels by real server-side Premium), shows `Join group` / `Apply to join group` with confirmation dialogs for joinable unjoined accounts (hiding non-joinable accounts in private groups and unjoined viewer channels), allows choosing which account to join from the bottom join button, and adapts the compose placeholder (`Relay a message…` / `Relay anonymously…`).
  - Configurable `Right-Align Relayed Messages` toggle, a linked `Show Sender Name in Bubble` toggle, and an `Aggregate Replies Across Accounts (Joined Channels)` toggle that merges replies from other accounts' `Replies` chats for channels joined by the current account.
- **Regex Filters** (`Cherrygram Preferences -> pStrikeZ Mod -> Regex Filters`)
  - Completely hides matched messages without leaving placeholder bubbles, and masks matched previews in the chat list (`Hidden message`).
  - Supports global rules, per-chat rules (accessible directly from the chat menu), case-insensitive & reversed matching, live regex validation, `Skip Shared Filters (Can Delete)` for chats where you have delete-message permissions, and `Hide Messages from Blocked Users` (with automatic cold-start blocked peer loading).
- **Repeat Message** (`Cherrygram Preferences -> pStrikeZ Mod`)
  - Adds a `Repeat` action to the message context menu across private chats, groups, and comment sections, with a configurable `Repeat Without Quote` toggle (channel comment sections always repeat without quote while preserving the replied-to comment) and full Account Relay support.
- **FixEmbed Plus** (`Cherrygram Preferences -> pStrikeZ Mod -> FixEmbed Plus`)
  - Opens X / Twitter (`x.com`, `twitter.com`, etc.) and Bluesky (`bsky.app`, etc.) links via FxEmbed Instant View with customizable `i.` instance domains (defaults: `i.fixupx.com` / `i.fxbsky.app`), optional 2-letter translation target language suffix, automatic `t.co` short-link resolution, and an explicit `INSTANT VIEW` button on link previews.
  - On Instant View or `t.co` resolution failure, shows a dialog with `Retry` / `Open Source` instead of auto-opening the browser, avoiding timeline pollution.
- **Replace Voice/Video Button with Send As** (`Cherrygram Preferences -> pStrikeZ Mod`)
  - Completely hides and disables the voice/round video recording button to prevent accidental triggers, frees up left compose-bar space, and shows the Send-As avatar on the right when input is empty (or a disabled dimmed Send button when only one sender is available), switching seamlessly to the normal Send button as soon as text or media is entered.
- **In-App GitHub Releases Updater**
  - Checks `pStrikeZ/Cherrygram` GitHub Releases for updates with in-app APK download and install.
- **Archived Chats Unread Counter Toggle**
  - Long-press `Archived Chats` (in either the chat list or the main menu) to hide/show the archive unread counter.
- **Commit Hash in Version Display**
  - Displays `v<version>-<short_sha>` in Settings and About screens.

## Downloads

Prebuilt Standalone APKs (`arm64-v8a` / universal) are built via GitHub Actions — grab them from the [Actions](https://github.com/pStrikeZ/Cherrygram/actions) artifacts or [Releases](https://github.com/pStrikeZ/Cherrygram/releases) page.

## Building Locally

Requires JDK 17, Android SDK 36 (`build-tools;36.0.0`), Android NDK `28.0.13004108`, and CMake `3.22.1`.

1. Clone the repository with submodules:
   ```bash
   git clone --recursive --shallow-submodules -b pstrikez-mod https://github.com/pStrikeZ/Cherrygram.git
   ```
2. Create `local.properties` in the project root (gitignored):
   ```properties
   sdk.dir=/path/to/Android/Sdk
   tg.appId=YOUR_APP_ID
   tg.appHash=YOUR_APP_HASH
   signing.storeFile=/path/to/your_keystore.jks
   signing.storePassword=YOUR_STORE_PASSWORD
   signing.keyAlias=YOUR_KEY_ALIAS
   signing.keyPassword=YOUR_KEY_PASSWORD
   ```
   (In CI, these are supplied via `TG_APP_ID`, `TG_APP_HASH`, `KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.)
3. Place your Firebase `google-services.json` in `TMessagesProj/`, `TMessagesProj_App/`, and `TMessagesProj_AppStandalone/`.
4. Build Standalone APK (`-Parm64Only=true` for faster single-ABI builds):
   ```bash
   ./gradlew :TMessagesProj_AppStandalone:assembleAfatStandalone -Parm64Only=true
   ```

## Upstream & Thanks

- Upstream [Cherrygram](https://github.com/arsLan4k1390/Cherrygram) by [arsLan4k1390](https://github.com/arsLan4k1390)
- [Telegram for Android](https://github.com/DrKLO/Telegram)
- [Catogram](https://github.com/Catogram/Catogram), [Nekogram](https://gitlab.com/Nekogram/Nekogram), [exteraGram](https://github.com/exteraSquad/exteraGram), [OwlGram](https://github.com/OwlGramDev/OwlGram), [Telegraher](https://github.com/nikitasius/Telegraher), and [Telegram Monet](https://github.com/c3r5b8/Telegram-Monet)

## License

Cherrygram is licensed under the [GNU General Public License v3.0 or later](LICENSE), with [additional terms](ADDITIONAL_TERMS.md) about attribution and the use of the Cherrygram name, logos and app icons.

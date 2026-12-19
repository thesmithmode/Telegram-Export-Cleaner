# Bot UI Kit — Telegram Export Cleaner

Open `index.html` to preview a simulated chat with sample data.

## Flow

1. `/start` → help text
2. Send `@durov` or `https://t.me/durov`
3. Pick a date range via inline keyboard
4. Bot shows "task accepted" with cancel button
5. Click cancel or wait for completion

## Components

- `TelegramChat.jsx` — chat frame (header, wallpaper, message list, composer)
- `Bubble.jsx` — in/out message bubbles with Telegram rounding
- `InlineKeyboard.jsx` — tap-grid attached below a bot message
- `BotFlow.jsx` — sample conversation and state transitions

See [localization](../../../docs/I18N.md) for the application strings.

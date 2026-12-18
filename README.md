# CoolPing (Zero-Ad, Ultra-Low Battery Android Pinger)

A lightweight replacement for Z Pinger designed specifically to keep your phone cool and minimize battery drain.

## Why CoolPing Doesn't Heat Up Your Phone
- **Zero Ads / Zero Tracking**: No ad SDKs, no WebViews, no background banners.
- **No CPU Wakelock**: Never forces your CPU to stay awake.
- **Ultra-Light TCP Ping**: Sends only a tiny TCP handshake (bytes, not full web pages).
- **Smart Notification**: Updates only when your connection drops or comes back online (never every 5s).
- **Ultra-Cool Mode**: Automatically slows down pinging when your screen is off, and backs off when offline.

## How to Get the `.apk` (Without Installing Android Studio)
1. Create a free repository on GitHub (e.g., `CoolPing`).
2. Extract this ZIP and upload all files (including the `.github` folder) to the repository.
3. Go to the **Actions** tab on GitHub.
4. Wait ~2 minutes for **Build CoolPing APK** to finish with a green checkmark.
5. Click the workflow run -> scroll to **Artifacts** -> download **CoolPing-APK**.
6. Extract the downloaded ZIP to get `app-debug.apk` and install it on your phone!

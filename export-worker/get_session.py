#!/usr/bin/env python3

import argparse
import getpass
import shutil
import subprocess
import tempfile

from pyrogram import Client

def generate_session(*, fallback=False):
    if fallback and not shutil.which("gh"):
        raise SystemExit("Install GitHub CLI and authorize it before starting fallback setup.")
    print("\n" + "=" * 80)
    print("Pyrogram String Session Generator")
    print("=" * 80)
    print("\nThis will create a session string for your Telegram account.")
    print("You'll need:")
    print("  • API_ID and API_HASH from https://my.telegram.org/apps")
    print("  • Your phone number (to receive SMS code)")
    print("  • Your 2FA password (if enabled)")
    print("\n" + "-" * 80 + "\n")

    # Get credentials
    api_id = input("Enter your TELEGRAM_API_ID: ").strip()
    api_hash = getpass.getpass("Enter API hash (hidden): ").strip()

    # Validate
    if not api_id or not api_hash:
        print("❌ API_ID and API_HASH are required")
        return

    if not api_id.isdigit():
        print("❌ API_ID must be numeric")
        return

    if len(api_hash) != 32:
        print(f"⚠️  API_HASH should be 32 characters, got {len(api_hash)}")

    # Create client and start interactive session
    print("\n" + "-" * 80)
    print("Starting authentication...\n")

    try:
        # Изолированная временная директория: session-файл (MTProto auth key)
        # удаляется автоматически при выходе из контекста, не попадает в git.
        with tempfile.TemporaryDirectory() as tmpdir, Client(
            name="temp_auth",
            api_id=int(api_id),
            api_hash=api_hash,
            workdir=tmpdir,
        ) as app:
            # This will prompt for phone number, SMS code, 2FA password
            session_string = app.export_session_string()
            if fallback:
                subprocess.run(
                    ["gh", "secret", "set", "TELEGRAM_FALLBACK_SESSION_STRING",
                     "--repo", "thesmithmode/Telegram-Export-Cleaner"],
                    input=session_string, text=True, check=True,
                )
                print("Fallback session saved to GitHub Actions. Primary secrets unchanged.")
                return

            print("\n" + "=" * 80)
            print("✅ Session generated successfully!")
            print("=" * 80)
            print("\n📋 Session String (store as GitHub Secret TELEGRAM_SESSION_STRING):\n")
            print(session_string)
            print("\n" + "=" * 80)
            print("\n📝 Next steps:")
            print("  1. Copy the session string above")
            print("  2. Add to GitHub Secrets: Settings → Secrets → TELEGRAM_SESSION_STRING")
            print("  3. Commit the code, push to main, and let CI/CD deploy automatically")
            print("\n⚠️  Keep this session string SECRET — it grants full access to your account!")
            print("=" * 80 + "\n")

    except Exception as e:
        if fallback:
            raise SystemExit(f"Fallback setup failed ({type(e).__name__})") from None
        print(f"Authentication error ({type(e).__name__})")
        print("Make sure your API_ID and API_HASH are correct")

if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--fallback", action="store_true",
                        help="Save the reserve account session directly to TEC Actions Secrets via gh")
    generate_session(fallback=parser.parse_args().fallback)

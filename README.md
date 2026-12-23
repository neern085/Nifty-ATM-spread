# NIFTY + SENSEX 9:30 CE + PE Android Backtester

Native Android Studio project using Kotlin + Jetpack Compose.

## Strategy
- NIFTY 50 (`NSE_INDEX|Nifty 50`) or SENSEX (`BSE_INDEX|SENSEX`), selected in the app
- Entry at 09:30 IST
- Buy one ITM CE (ATM strike minus 50) and one ATM PE
- Same nearest upcoming expiry for both legs
- Compare exits: 10:00, 10:30, 11:30
- One lot each; lot size read from Upstox contract response
- Net P&L subtracts the user-entered estimated round-trip charges

## Open in Android Studio
1. Extract the project ZIP.
2. Open the `Nifty930Android` folder in Android Studio.
3. Use JDK 17.
4. Allow Gradle sync.
5. Run on an Android device/emulator (Android 8.0/API 26 or newer).

## Upstox requirements
Requires a valid Upstox OAuth access token accepted as a Bearer token and access to Upstox expired-instrument APIs (typically an eligible Upstox Plus subscription). An Analytics token is not automatically the same as an OAuth access token. The app does not perform OAuth login/refresh; paste a valid current token locally in the app.

## API endpoints used
- Expired expiries
- Expired option contract metadata
- Expired option 1-minute historical candles
- Selected NIFTY or SENSEX index 1-minute historical candles

Confirm the current endpoint schemas and entitlements against Upstox's official API documentation before use. The implementation is a starter project and may need small schema adjustments if Upstox changes its response structure.

## Important limitations to validate before trusting results
- Entry is modeled at 09:30 candle OPEN.
- Exits use 09:59, 10:29 and 11:29 candle CLOSE.
- It uses candle close/open, not bid/ask quotes or actual fills.
- Holidays/missing candles are skipped.
- Strike spacing is not hardcoded: ATM PE is the listed put strike nearest spot, and ITM CE is the closest listed call strike below spot. This allows NIFTY and SENSEX contract grids to differ.
- P&L uses one lot per leg and a user-entered estimated charge.
- The first version does not export CSV, persist cache, or use background work.
- Verify several dates against Upstox charts and check the exact API response field names.

## GitHub
Create a new empty GitHub repository, then from this project folder run:
```bash
git init
git add .
git commit -m "Add NIFTY and SENSEX index selection to 9:30 options backtester"
git branch -M main
git remote add origin https://github.com/YOUR_USERNAME/YOUR_REPOSITORY.git
git push -u origin main
```

Never commit API tokens. The token field is masked and held only in app memory while the app runs.

## SENSEX support
The app includes a NIFTY/SENSEX selector. For SENSEX it requests the Upstox index key `BSE_INDEX|SENSEX` (also used in Upstox sample code), then obtains the matching expiry list and option contracts. It derives the closest ATM put and nearest lower ITM call from the actual returned contract strikes rather than assuming a fixed 50-point interval. Confirm that your Upstox account has expired SENSEX option history for the selected dates.

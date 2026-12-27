# GrandLandParty (`v1.0.2`)

Lightweight Paper party plugin (up to `8` players, pure Java 17 / Paper API, zero NMS) designed to pair with `minecraft:locator_bar = false` so friends can privately track each other without PvPers seeing them — and team up for Party Portal Squad Drops in `GrandLandExtraction`.

## Features
- **Friend Locator HUD (`/party hud`) & Coordinates (`/party coords`):** Toggleable actionbar showing live relative directional arrows (`↑ ↗ → ↘ ↓ ↙ ← ↖`) and distance in blocks to online party members (invisible to non-party players).
- **Private Party Chat (`/pc <msg>` or `/pc` toggle):** Talk privately with your party.
- **Friendly Fire Protection (`/party ff`):** Prevents accidental melee/projectile hits between party members (OFF by default; leader can toggle).
- **Fee-Safe Party Summon (`/party summon [player]`):** Dispatches normal `/tpahere` requests so RankHomeCost teleport fees and confirmations still apply cleanly.

## Commands & Permissions
- `/party` (alias `/p`), `/pc` — `grandlandparty.use`
- `/party reload` — `grandlandparty.admin`

## Build
```bash
node build.mjs
```
Produces `dist/GrandLandParty-1.0.2.jar`.

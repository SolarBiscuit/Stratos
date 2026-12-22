<p align="center">
  <img src="docs/logo/stratos-banner.png" alt="Stratos: weather for Minecraft Forge 1.20.1" width="100%">
</p>

# Stratos

Named Vapora until 2026-11-12 (0.2.2 and older); the earlier Stratos (0.10.0 and older) is the sky mod, now Atmosphera.

Weather for the Atmosphera suite (Forge 1.20.1). Version 0.7.2.

- **Kinds of rain:** drizzle, light rain, rain, heavy rain and storms, decided on the server for each spell, with a
  forecast. In singleplayer the world's own server decides.
- **One weather for the family:** Atmosphera's sky and fog, Gale's wind, Torrente's rain rings and Stratos's rain follow the
  same state, through AtmospheraLib's Weather service.
- **Each kind looks its own:** drizzle is short, thin and faint; heavy rain and storms have more, longer, darker
  streaks. Timing stays vanilla's.
- **Sandstorms:** a rain spell over a dry sandy biome (deserts, badlands) blows small sand grains along the wind
  under a thin sand haze (0.5.1: never over Biomes O' Plenty's Scrubland or a biome in `stratos:no_sandstorm`), and with
  Atmosphera 0.12.0 the fog closes in tan.
- **Rain on the GPU:** fine streaks drawn in one call, as heavy as the weather is, slanted by the wind, stopped by
  roofs. Snow stays vanilla's.

- **Gameplay is vanilla's:** crops, fire and mob spawning follow vanilla's rain. The one exception is the optional sandstorm effects (below).

Needs AtmospheraLib 0.17.11 or newer (current builds: Stratos 0.7.2, AtmospheraLib 0.17.11). Optional on both sides: a client without Stratos joins a server with it, and the
reverse. On a server without Stratos, clients use vanilla's rain levels (no forecast).

## Settings
- `config/Atmosphera/stratos-client.toml` (Video Settings, page "Stratos"): the rain renderer, its density and opacity. Settings are grouped in dropdowns (closed by default, and remembered); without Xenon or Embeddium, the library's settings screen shows the same groups.
- `config/Atmosphera/stratos-server.toml`: the weather model, the share of each kind of rain, how patchy rain is, and `weather.sandstorm_effects` (on by default): in a sandstorm, walking into the wind is up to 12% slower and hostile mobs within 64 blocks lose up to 40% of their follow range. Set it to false for visual-only sandstorms.
- `/stratos status | set <kind> [intensity] | auto | reload` (operators).

## Cloud field (0.5.0 to 0.5.6, removed in 0.6.0)
Archived with Atmosphera's clouds, its only reader: `LegacyCode/Stratos/0.5.6-synoptic-field/` in the Atmosphera
repository. A world's `data/stratos_field.dat` is no longer read. What it was:
- **What it did:** the server kept one coarse 2D cloud field per dimension. The wind, the weather, the terrain and
  the biomes shape it, and it is synced to players, so everyone sees the same clouds in the same place.
- **What clients need:** Atmosphera 0.16.0 to draw it. Until then the field runs and syncs, and the clouds look as
  before. A client without Atmosphera, or a server without Stratos, keeps the old per-client clouds.
- **Settings:** the `field` group in `stratos-server.toml`: `enabled`, `dimensions`, `tile_budget` (512; farther tiles,
  and the margin round each player's view, step every second step) and `max_tiles` (1024). A client-only dev option, `field.local` in `stratos-client.toml`, runs
  the solver on the client.
- **Commands:** `/stratos field info` (operators) shows the tiles, the time a tick, the sync per player and the last
  save, also in the server log; `/stratos field bench <players>` (permission level 4) times the field for that many
  far-apart fake players over 60 s.
- **Save file:** `data/stratos_field.dat` in each dimension. A corrupt file is ignored and the field starts fresh.
- **Cost (test server, 12 far-apart players):** 1.70-1.76 ms a tick, 1.94-1.97 KB/s of sync a player. Details:
  `docs/Stratos/STRATOS-SYNOPTIC-FIELD.md`, "Stratos 0.5.0".

## Licence
All Rights Reserved (see `LICENSE`): the source is published to be read; unmodified jars may be included in modpacks
with credit.

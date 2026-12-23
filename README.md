<p align="center">
  <img src="docs/logo/stratos-banner.png" alt="Stratos: weather for Minecraft Forge 1.20.1" width="100%">
</p>

# Stratos

Weather for the [Atmosphera](https://github.com/SolarBiscuit/Atmosphera) suite (Forge 1.20.1). **Current version: 0.7.4.**

Named Vapora until 2026-11-12 (0.2.2 and older); the earlier Stratos (0.10.0 and older) is the sky mod, now Atmosphera.

> **Client and server, optional on both.** A client without Stratos joins a server with it, and the reverse. On a server
> without Stratos, clients use vanilla's rain levels (no forecast). In singleplayer the world's own server decides.

## Features

- **Kinds of rain:** drizzle, light rain, rain, heavy rain and storms, decided on the server for each spell, with a
  forecast.
- **One weather for the family:** Atmosphera's sky and fog, Gale's wind, Torrente's rain rings and Stratos's rain follow
  the same state, through AtmospheraLib's Weather service.
- **Each kind looks its own:** drizzle is short, thin and faint; heavy rain and storms have more, longer, darker
  streaks. Timing stays vanilla's.
- **Rain on the GPU:** fine streaks drawn in one call, as heavy as the weather is, slanted by the wind, stopped by
  roofs. Snow stays vanilla's.
- **Sandstorms:** a rain spell over a dry sandy biome (deserts, badlands) blows sand along the wind, with a haze, gust
  fronts, grit and hopping grains, and dust walls on the High preset. A storm ends where the desert does, roofs and block
  walls keep sand off, and with Atmosphera the two draw one haze. Never over Biomes O' Plenty's Scrubland or a biome in
  `stratos:no_sandstorm`.
- **Dust storms:** savannas and Biomes O' Plenty's wastelands get a browner, thinner storm.
- **Gameplay is vanilla's:** crops, fire and mob spawning follow vanilla's rain. The one exception is the optional
  sandstorm effects (below).

## Settings
- `config/Atmosphera/stratos-client.toml` (Video Settings, page "Stratos"): the rain renderer, its density and opacity,
  and the sandstorm options. Settings are grouped in dropdowns (closed by default, and remembered); without Xenon or
  Embeddium, the library's settings screen shows the same groups.
- `config/Atmosphera/stratos-server.toml`: the weather model, the share of each kind of rain, how patchy rain is, and
  `weather.sandstorm_effects` (on by default): in a sandstorm, walking into the wind is up to 12% slower and hostile mobs
  within 64 blocks lose up to 40% of their follow range. Set it to false for visual-only sandstorms.
- `/stratos status | set <kind> [intensity] | auto | reload` (operators).

## Requirements
- Minecraft **1.20.1** with Forge **47.x**
- [AtmospheraLib](https://github.com/SolarBiscuit/AtmospheraLib) **0.17.11** or newer (current build: 0.19.0)

## License
All Rights Reserved (see [`LICENSE`](LICENSE)): the source is published to be read; unmodified jars may be included in
modpacks with credit.

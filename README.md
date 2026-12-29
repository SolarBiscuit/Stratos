<p align="center">
  <img src="docs/logo/stratos-banner.png" alt="Stratos: weather for Minecraft Forge 1.20.1" width="100%">
</p>

<p align="center">
  <a href="https://github.com/SolarBiscuit/AtmospheraLib"><img src="docs/img/family/requires-atmospheralib.png" width="220" alt="Requires AtmospheraLib"></a>
</p>

<p align="center">
  <a href="https://github.com/SolarBiscuit/Atmosphera"><img src="docs/img/family/atmosphera.png" width="108" alt="Atmosphera: sky"></a>
  <a href="https://github.com/SolarBiscuit/Lumis"><img src="docs/img/family/lumis.png" width="108" alt="Lumis: light"></a>
  <a href="https://github.com/SolarBiscuit/Torrente"><img src="docs/img/family/torrente.png" width="108" alt="Torrente: water"></a>
  <a href="https://github.com/SolarBiscuit/Gale"><img src="docs/img/family/gale.png" width="108" alt="Gale: wind"></a>
  <a href="https://github.com/SolarBiscuit/Stratos"><img src="docs/img/family/stratos.png" width="108" alt="Stratos: weather"></a>
  <a href="https://github.com/SolarBiscuit/AtmospheraLib"><img src="docs/img/family/atmospheralib.png" width="108" alt="AtmospheraLib: the shared library"></a>
</p>

# Stratos

Weather for the [Atmosphera](https://github.com/SolarBiscuit/Atmosphera) suite (Forge 1.20.1). **Current version: 0.8.1.**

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
  roofs.
- **Snow on the GPU:** flurries, steady snow, heavy snow and blizzards in five styles (Stratos, Pixel, Crystal, Storybook, Powder), at Low,
  Medium or High quality. The wind leans it and gusts bring swirling flurries; on mountains rain turns to sleet and then to snow with
  height; a blizzard whites out the distance, with Atmosphera in its fog too. On clear mornings in frozen land fine ice glitters in the
  air.
- **Sandstorms:** a rain spell over a dry sandy biome (deserts, badlands) blows sand along the wind, with a haze, gust
  fronts, grit and hopping grains, and dust walls on the High preset. A storm ends where the desert does, roofs and block
  walls keep sand off, and with Atmosphera the two draw one haze. Never over Biomes O' Plenty's Scrubland or a biome in
  `stratos:no_sandstorm`.
- **Dust storms:** savannas and Biomes O' Plenty's wastelands get a browner, thinner storm.
- **Gameplay is vanilla's:** crops, fire and mob spawning follow vanilla's rain. The exceptions are the optional
  sandstorm and blizzard effects (below).

## Settings
- `config/Atmosphera/stratos-client.toml` (Video Settings, page "Stratos"): the rain renderer, its density and opacity,
  the snow's style, quality, amount, size, speed, wind and more, and the sandstorm options. Settings are grouped in dropdowns (closed by default, and remembered); without Xenon or
  Embeddium, the library's settings screen shows the same groups.
- `config/Atmosphera/stratos-server.toml`: the weather model, the share of each kind of rain, how patchy rain is, and
  `weather.sandstorm_effects` (on by default): in a sandstorm, walking into the wind is up to 12% slower and hostile mobs
  within 64 blocks lose up to 40% of their follow range. Set it to false for visual-only sandstorms.
  `weather.blizzard_effects` (off by default): walking into a blizzard's wind is up to 12% slower.
- `/stratos status | set <kind> [intensity] | auto | reload` (operators).

## Requirements
- Minecraft **1.20.1** with Forge **47.x**
- [AtmospheraLib](https://github.com/SolarBiscuit/AtmospheraLib) **0.19.3** or newer

## License
**LGPL-3.0-only.** Copyright (C) 2026 SolarBiscuit. You may use, change and share it, also in modpacks. If you distribute a changed
version, its source has to stay open under the same license, with credit to SolarBiscuit and a link to this page. See
[`LICENSE`](LICENSE), [`LICENSE.GPL-3.0`](LICENSE.GPL-3.0) and [`NOTICE`](NOTICE). AtmospheraLib, which Stratos needs, is a separate
mod under GPL-3.0-only.

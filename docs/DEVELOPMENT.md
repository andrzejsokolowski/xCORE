# Development

To send a change, read [CONTRIBUTING.md](../CONTRIBUTING.md) first.

## Build

You need PowerShell 7, JDK 17 and Starsector 0.98.5a-RC10. Run these from the repository root, with `-Game` or `-Jdk` for custom paths:

```powershell
./build.ps1 -Test
./build.ps1 -Test -Package
```

The first command builds the jars and runs the tests. The second also writes the installable ZIP and its checksum to `release/`.

## How it works

| Part | Job |
| --- | --- |
| `src/plugin` | The mod itself. Loads the agent into the running game and shows the status message. |
| `src/agent` | Runs the AI on several threads. `AiPass` splits the work, `Tuner` picks the thread count, `View` keeps what an AI sees of other ships consistent during its turn, `NearbySet` speeds up lookups, `Ranges` asks weapon range listeners once per frame, `Local` holds what each thread keeps for itself. |
| `src/patcher` | Changes the game's classes in memory. Runs in its own class loader together with ASM. |

The game has already loaded its classes by then, so Java only allows changes inside method bodies. The patcher checks every patch before it applies any, and applies all or none. If a class that loads later cannot be patched, xCORE takes its patches back out and says so. The class names it looks for are obfuscated and change between game versions.

Ships are handed out one at a time, but a fighter wing or the parts of a station stay together and in order. AI from other mods, and ships with a ship system or phase cloak from a mod, run on the main thread afterwards.

## Try it in the game

The tests cannot play a battle. Before a release, fight large battles in the campaign, with and without other mods. These Java options help. Add them to `vmparams`:

| Option | Effect |
| --- | --- |
| `-Dxcore.threads=6` | Overrides the thread setting |
| `-Dxcore.bench=true` | Switches between the original and the split versions every frame and prints the time of each |
| `-Dxcore.stress=true` | Reports every failed AI step and never switches off |
| `-Dxcore.delay=true` | Adds short waits between threads, which makes rare timing errors far more likely |
| `-Dxcore.checkgrid=true` | Compares every nearby-object lookup with the original |
| `-Dxcore.failtest=600` | Makes AI steps fail from that pass on, to test the switch-off |

Use `xcore.stress` and `xcore.delay` together with more threads than cores to look for timing errors. The output goes to the Java console, not to `starsector.log`. Measure speed with a single game client open.

## Further reading

[Starsector Wiki](https://starsector.wiki.gg/) · [Modding guide](https://starsector.wiki.gg/wiki/Modding)

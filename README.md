# Starsector Coop

**A campaign co-op mod for Starsector (2–4 players: host + up to 3 guests).** Fly your own fleet through a shared sector, trade from
the same markets, hunt shared bounties, and manage colonies together. The host runs the world; guests' games mirror it.
Your ships, cargo, credits, officers, and skills stay yours.

<p>
  <a href="https://github.com/openmans/starsector-coop/releases">Releases</a> &nbsp;·&nbsp;
  <a href="#quick-start">Quick start</a> &nbsp;·&nbsp;
  <a href="docs/player/LIMITATIONS.md">Known limitations</a> &nbsp;·&nbsp;
  <a href="CHANGELOG.md">Changelog</a> &nbsp;·&nbsp;
  <a href="FEATURE.md">Feature status (what works / what does not)</a>
</p>

Русский перевод: [docs/player/ru/](docs/player/ru/)

> [!IMPORTANT]
> **Co-op 0.3.0 is a chat and pointing release, for Starsector `0.98.5a-RC9`.** The chat is now a
> window over the running campaign instead of a modal dialog (`F8`), chat lines that know a place
> end in clickable coordinates, and a **PING** button in the bottom-right corner turns the mouse
> into a pointer for your partner. It also ships a one-click Windows launcher
> (`Starsector Coop Launcher.exe`), native joint battles (live piloting, or an AI ally with an
> observer seat), a read-only observation window that mirrors your partner's dialogs, the
> partner's supplies/fuel/cargo panel, "both saved" and a one-press support report. Every player
> must run the same build on 0.98.5a-RC9 and back up their saves before upgrading. The Wingman
> Project is neither needed nor supported; joint battles are built into the mod.

## What you share

| Part of the campaign | How it works |
| --- | --- |
| Sector and exploration | See your partner's fleet and the same NPC fleets. Survey progress, explored ruins, and salvaged wrecks are shared. |
| Campaign time | Any player can toggle global pause (when `coop.allowGuestPause` is on) and fast-forward together. Interaction dialogs pause the campaign; battles do not - `coop.liveWorldInCombat` (default `true`) keeps the world running at 1x so a partner can keep playing or join the fight. `coop.pauseOnGuestScreens` (default `true`) pauses for vanilla guest screens; the campaign map and chat never pause. |
| Battles | Transparent reinforcement within `coop.allyJoinRange` (default `3000 su`): partners get a live join prompt to fly their own ship in the same battle, or to send their fleet as **AI allies** while they watch the fight from an **observer seat** - no ship, no input, camera on the fight. |
| Watching a dialog | Your partner's open dialog is mirrored on your screen in read-only form: native for stations, markets and sector objects, a text mirror where the engine forbids it (fleet, player-owned screens and dialogs with no world target). It closes on its own when they close, disconnect, or stop updating. |
| Markets and storage | Buy from shared open, black, and military markets. Use the same storage locker (with automatic chunking for large ship lockers). Take turns docking at a market. |
| Colonies, bounties, and reputation | Govern the same colonies under one faction (with synced administrators and configurable `coop.incomeSplit`). Host person/system bounties, commission payouts and whitelisted storyline flags replicate to guests. |
| Player transfers & comms | Click a partner's fleet for live **Comm Link**, trade credits/cargo/ships atomically via the direct Trade UI (`Intel → Coop Session → Trade with Partner` or Comm Link), talk in the chat window (`F8` / `coop.chatKey`; the world keeps running while you type), or use shared storage and jettisoned pods. |
| Reading each other | The `COOP` line carries ping, loss and transport. Under it one row says where your partner is (`Artur · Al Gebbar · 1 240 su`, or `another system`, or `no data`), another shows their supplies and daily drain, fuel against the tank (with the per-light-year cost) and how full their holds are, and a third reads `Both saved - safe to quit` once you have both written a save. `F9` opens the game's own ship cards for their fleet. When the world is paused the banner names the holder and the reason: `Paused · guest Artur · fighting "Pirate Cruiser"`. |
| Networking & security | Supports LAN, UPnP/NAT-PMP, optional standalone CGNAT TCP relay (`coop.relayAddress` / `coop-launcher.jar --relay <port>`), and opt-in AES-256-GCM frame encryption (`coop.encryption=aes-gcm` with `coop.password`). |

The [limitations guide](docs/player/LIMITATIONS.md) explains the details, including storage fees,
local trade effects, missions, and differences between the two screens.

## Chat, coordinates and pointing

The chat is a window, not a dialog. `F8` (`coop.chatKey`) collapses or expands it; while it is open
the campaign keeps ticking and the mouse still drives the fleet, so a message never costs you a
turn. Type with any layout (Cyrillic included — the engine hands the window the same characters its
own text fields get), press Enter to send, and Up/Down to walk the lines you have already sent.
Esc collapses the window and keeps the draft for next time. Collapsed, the window is not drawn at
all — no title bar, no counter, nothing over the map; F8 is the whole entry point and the draft, the
sent history and the unread count are waiting for you when it comes back.

Anything said about a place can be clicked. A chat line that knows a spot ends in a coordinate tail:

```text
[Artur] the derelict is here [Al Gebbar 1250, -340]
```

Click a tail that names an entity and the game lays in a course to it. Click one that is only
numbers and the coordinates go to the clipboard, with a line in the feed saying so. The camera is
deliberately not moved: the campaign API has no "look here" call, and a mod that guessed at one
would be fighting the player's own scroll.

The **PING** button in the bottom-right corner of the map points at empty space, which `F10` cannot:
press it, then left-click anywhere on the map and the spot lands as a mark on your partner's screen
(the system comes from your viewport, the label from the entity under the cursor). Right-click or
Esc leaves the mode, and the mode is capped at 30 pings a second. `F10` still works too — it marks
the open dialog's target, your course, or your own fleet, whichever the engine can name. A mark sent
by a guest reaches every other guest: the host relays it and keeps the original author's name on the
line.

## Battles together

Joint battles are **native**: both players fight the same real-time battle, so no extra mod is
needed on either PC.

- When one side fights, the other gets a **live join prompt** if their fleet is within
  `coop.allyJoinRange` (default `3000 su`). They can send their fleet in as an **AI ally** and
  watch the fight from an **observer seat** (the arena opens with no ship and no input; the camera
  follows the live ships), or fly their own ship live in the shared battle.
- **Shift follows the cursor** inside a live battle, as in vanilla, and the **right mouse button**
  raises the shield. Joining gives you a pilot seat, not a command chair: no deployment screen, and
  no reinforcements to spend, though the arena's command points come from your own character.
- Watching your partner shop or talk: their dialog opens on your screen read-only - the real
  vanilla dialog at a station or sector object, a text mirror for fleet and player-owned screens,
  which the engine cannot show natively. It always closes, and it never lets you act on their world.
- Damage is real: a ship lost in a shared battle is lost in the campaign for its owner, and the
  result is reconciled into the shared campaign by the same path as a solo battle.
- Manual piloting needs no other mod: a partner who joins the live battle flies one of their own
  ships while the fight owner keeps command. The old Wingman Project integration was removed long
  ago - no third-party mod is required, offered or supported.

## Requirements

- **Starsector `0.98.5a-RC9` on both PCs**, with Ironman off. Co-op uses Normal campaign mode.
- **The same co-op build and other mods on both PCs**, including matching mod versions.
- **Launcher on Windows (`Starsector Coop Launcher.exe` / `Coop Launcher.cmd`).** Three modes (**Install / Update**, **Host a game**, **Join a game**) using the Java runtime bundled with Starsector. The desktop launcher is Windows-only in this release; Linux/macOS players set the same values by hand in the settings file or with `-D` properties.
- **A connection to the host's PC.** Use a LAN, VPN, IPv6, port forwarding, or a router with
  UPnP/NAT-PMP. The default port is `7777`; forward both TCP and UDP if configuring it manually.
  See the [connection guide](docs/player/CONNECT.md).

The games check versions and builds when connecting and reject mismatched installations.

## Quick start

### 1. Install on both PCs

**One-click on Windows (recommended):** download **`Starsector Coop Launcher.exe`** from the
[latest release](https://github.com/openmans/starsector-coop/releases/latest), run it, pick
`starsector.exe`, and click **Install & Launch**. It downloads `coop-0.3.0.zip`, unpacks to `<Starsector>\mods\coop`,
backs up and patches `vmparams` (repairing broken tuning-pack classpaths too), and enables `"coop"`
in `mods\enabled_mods.json`.

**Manual install:** download `coop-0.3.0.zip` (not GitHub's source ZIP) and extract it into
`<Starsector>\mods\coop` so the files sit directly inside that folder:

```text
Starsector/
└── mods/
    └── coop/
        ├── Starsector Coop Launcher.exe
        ├── Coop Launcher.cmd
        ├── mod_info.json
        └── jars/
            ├── coop.jar
            ├── coop-forks.jar
            ├── coop-launcher.jar
            └── flatlaf.jar
```

Open **`Starsector Coop Launcher.exe`** (or **`Coop Launcher.cmd`**) and use the **Install / Update**
tab to run **Fix vmparams & mods** or **Install / Update** from GitHub.

For manual setup or a failed install check, follow the [installation guide](docs/player/INSTALL.md).

### 2. Send an invite

| Host | Guest |
| --- | --- |
| Choose **Host a game**. Leave **Campaign** on `New campaign`, or select a saved campaign to continue. | Choose **Join a game**. |
| Press **Copy invite** and send the line to your partner. | Press **Paste invite** to fill in the address, port, password, and world settings. |

The invite includes the session password you set (in clear text). Share it privately with your partner.
The same Host/Join lobby is also available from the green **CO-OP** button on Starsector's title
screen, and in-game via **F7** during a campaign.

### 3. Check the connection and play

1. The host presses **Check connection** and leaves the launcher open.
2. The guest presses **Check connection** with the invite pasted in.
3. Both press **Launch Starsector**, then **Play** in Starsector's own launcher.
4. Follow the save advice shown in the co-op launcher: start a **New Game** for a fresh campaign,
   or load the co-op save it names.

A failed check has details in the launcher. The [connection guide](docs/player/CONNECT.md) covers
router setup, firewall rules, and the messages shown when a connection fails.

## Before starting a campaign

**Keep your co-op saves and stay on the same build.** The host's save holds the campaign, and both
players' saves require the mod. To rejoin, load your co-op save; starting a new game with the same
seed does not restore your progress. The host keeps a per-player save vault (`saves\coop_vault`):
each guest's personal save is streamed to the host on every save and is sent back when the lobby
starts. Save compatibility across mod releases is not guaranteed.

A few other limits affect how you play:

- **Story & abyssal content:** the Galatia Academy chain runs on the host. Supported temporary
  abyssal systems, free-standing abyssal lights, and slipstream encounters are shared and now also
  trigger around guests travelling away from the host (`CoopGuestEncounterTrigger`).
- **Weather and ghosts:** hyperspace storm state, Host slipstreams and Leviathan trails are shared.
  Guest ability surges and cosmetic ghosts stay local; star flares and visual timing can differ.
  Native storm/boost and ghost/trail visual acceptance remains open for this preview.
- **Solo play:** disable the mod for separate solo campaigns. Co-op rules apply while it is enabled,
  even without a connected partner.

Read [what is and is not shared](docs/player/LIMITATIONS.md) before committing to a long campaign.

## Report a problem

**Collect reports before relaunching the game**, which rewrites `starsector.log`.

On both PCs, open **Logs → Save a bug report** in the co-op launcher. Then
[open an issue](https://github.com/openmans/starsector-coop/issues/new/choose) with both report ZIPs,
what each player was doing, and any `[COOP-DOCTOR]` line from the session-ending dialog or
`report.txt` inside the ZIP.

In game, **Intel → Coop Session → Copy Report** puts one block on the clipboard: build, game
version, mod list, the `COOP-*` codes seen this session and the last 80 log lines, with anything
that looks like a password redacted. When the clipboard is unavailable the page shows the same text
and offers a button that writes it into `starsector.log` between `COOP-REPORT-BEGIN` and
`COOP-REPORT-END`, so the report travels with the log you were going to send anyway.

Reports include connection addresses and, by default, your newest save. Review them before posting
publicly. The [reporting guide](docs/player/REPORTING.md) lists the contents and explains how to
collect logs if the launcher cannot run.

## Development

Start with the [developer guide](README_DEV.md) for builds, tests, the two-client setup, the agent
bridge, and release packaging. The [design document](docs/COOP_MP_DESIGN.md) describes the
architecture; the [implementation plan](docs/COOP_MP_IMPLEMENTATION_PLAN_V1.md) records the phases.
What is actually shipped versus what is still open is kept in the [roadmap](docs/ROADMAP_V2.md).

## License

The mod's own code, data, and documentation use **CC BY-NC 4.0**. See [LICENSE](LICENSE) for the
full terms, the exception for Fractal Softworks, and notices covering game-derived and third-party code.

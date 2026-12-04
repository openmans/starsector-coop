# Starsector Coop V1 (0.3.0)

Two to four people, two to four copies of Starsector 0.98.5a-RC9, one campaign. The sector is generated once
from a shared seed and everyone flies around in it at the same time, on one calendar. The host's game
is the authority: it runs the NPC fleets, the markets, the economy and the colonies, and every
guest's game mirrors them. Joint battles are native: partners can fly their own ships in the same
real-time fight, or send their fleet in as an AI ally and watch the battle from an observer seat.
Your partner's open dialog mirrors onto your screen read-only, a small panel under the link line
shows their supplies, fuel and cargo fill, and the chat is a window over the running campaign whose
lines carry clickable coordinates. Author: AyoKeito.

Everyone needs the same `coop-0.3.0.zip` from the [latest release](https://github.com/openmans/starsector-coop/releases/latest).
Keep copies of every save before updating.

Русский перевод: [docs/player/ru/](ru/)

## Requirements

- Starsector `0.98.5a-RC9` on every PC, in Normal campaign mode with Ironman off. All players need
  the same co-op build and the same versions of every other enabled mod.
- The host's machine reachable from each guest, by one of: a VPN pseudo-LAN, IPv6, a port forward you
  add yourself, or UPnP/NAT-PMP. `docs/player/CONNECT.md` walks through all four and explains what
  the connection doctor writes to the log. Only the host needs this; nothing dials a guest.
- Windows for the desktop launcher. On any other OS the settings file and the `-D` properties still
  work by hand.

## Installing

`docs/player/INSTALL.md` is the guide, and every player follows all of it. Three steps: unzip so
`mod_info.json` sits in `<Starsector>\mods\coop`, put `..\mods\coop\jars\coop-forks.jar;` at the
front of the `-classpath` in `<Starsector>\vmparams`, tick the mod in Starsector's launcher. The
co-op launcher's install check does the last two with a **Fix** button; the guide keeps the hand edit
for installs where that write is refused.

The rest is `Coop Launcher.cmd`, in the mod folder. It runs on the JRE that ships with the game, so
there is nothing to install. It checks the install and names what is wrong with it, writes your
settings into `saves\common\coop_options.json.data`, and starts the game. There is no automatically
generated password: type one to gate the session, or leave it empty for an open session. The host presses
Copy invite; the guest presses Paste invite and has the address, port, password (if set), seed,
sector size and star age in one go.

The same Host / Join lobby is on Starsector's title screen behind the green **CO-OP** button, with
automatic UPnP/NAT-PMP port mapping when the host opens it. In a running campaign, **F7** opens the
same native Host / Join dialog.

## What it is

- Host plus up to three guests (`coop.maxGuests=1..3`, default `1`). Not a server browser: each
  guest is given the host's address and connects to it. A relayed session carries the same guest
  limit; UDP cannot traverse the relay, so state updates ride TCP.
- The host's engine decides the world. Where the games disagree, the host is right and guests are
  corrected.
- Your fleet, cargo, credits, officers and skills are yours. The world is shared.

## What works

**Time.** One campaign clock. It moves for everyone or for nobody. Interaction dialogs pause the
campaign on both sides. Battles do not: with `coop.liveWorldInCombat=true` (the default) the world
keeps running at 1x while someone fights, so a partner can keep playing, trade, or join the battle;
set it to `false` to pause the campaign during combat instead. Vanilla guest screens pause while
open when `coop.pauseOnGuestScreens=true` (the default); the campaign map and chat
never pause. The status line names who is holding the clock. Fast-forward is shared and both clocks
speed up together.

**The world.** Your partner's fleet is on your map with its real ships, cargo, sensor profile and
abilities. Patrols, traders, pirates and bounty fleets are simulated once by the host and mirrored,
including the ones chasing your partner. Salvage, surveys and exploration are shared, so one of you
looting a wreck means both of you see it gone. Markets, shop stock, officer pools and bar offers are
shared, and docking refreshes what you see, on the open market, the black market and the military
submarket alike. Faction reputation is shared, which means your partner's smuggling shows up on your
standing. Cargo pods are shared too, and they are how you hand your partner fuel or supplies:
jettison it, they fly over and pick it up.

**Ambient world preview.** Host-generated slipstreams and slipsurges, floating native hyperspace
wrecks, supported abyssal systems, lights and storm phases are replicated. Leviathan trails arrive as
checkpoints, and the guest has a restricted set of local cosmetic sensor ghosts. Visual matching and
the full range of native storm and light interactions still need in-game checking; this preview does
not claim complete parity.

**Handing things over.** `Intel → Coop Session → Trade with Partner` opens a two-phase atomic trade
window for credits, cargo and ships, with no docking required — it works across systems. Both sides
lock an offer, then both confirm; each game validates and applies its own half, and a refused
validation or a diverged offer on either side stops the whole exchange. Storage is one locker at every
market that has one: whichever of you pays the 5000 credits opens it for both, and a ship parked by one
of you comes out for the other with its refit, weapon groups, hull damage and modules intact. Each game
bills its own monthly fee for the contents. Credits can also move from a Send credits row on the Coop
Options page, or through Comm Link, with the amount put back if it cannot be delivered.

**Chat.** **F8** (`coop.chatKey`) collapses or expands a chat window over the campaign map. The world
keeps running and the mouse keeps driving the fleet while it is open - it is not a dialog and it
does not take the screen. Type in any layout (Cyrillic included), Enter sends, Esc collapses the
window and keeps the draft, and Up/Down walk the lines you have already sent. Collapsed the window is
not drawn at all - no title bar, no counter - and F8 brings it back. A line that knows a place ends
in a coordinate tail,
`[Al Gebbar 1250, -340]`: click it and the game lays in a course when the tail names an entity, or
copies the coordinates to the clipboard when it is only numbers, with a line in the feed saying so.
The camera is not moved - the campaign API has no "look here" call.

**Pointing at a spot.** **F10** marks the open dialog's target, your course, or your own fleet. For
empty space, press **PING** in the bottom-right corner of the map and left-click anywhere: the click
is converted through the campaign viewport and the mark lands on your partner's screen with the
system name and the entity under the cursor, as a feed line, a HUD notice for a few seconds and a
line in the chat window with the same clickable tail. Right-click or Esc leaves the mode; it is
capped at 30 pings a second. With three or four players, a guest's mark is relayed by the host to
every other guest with the original author's name on the line.

**Colonies.** One player faction with multiple governors. Every player can found colonies, build
industries and run the construction queue on the same colonies, one at a time in the colony screen.
Monthly income splits according to `coop.incomeSplit` (default `equal`; `host-banks` pays the host).
Raids and bombardments work in both directions, and an incoming expedition raises a warning with a
countdown on every screen.

**Bounties and reputation.** Host person and system bounties replicate to guests (`BOUNTY_SET`); when
a guest kills a bounty target, the host settles it and pays the guest (`CREDITS_GRANT`). Faction
reputation and whitelisted storyline flags are shared. Contacts and their offers stay local to each
player, but an accepted contact mission appears in the partner's Intel as a read-only Coop entry
(contact, deadline, reward, state) that pays nothing on the mirror side.

**Combat.** Joint battles are native. Whoever gets engaged starts the fight on their own PC and keeps
command. A partner whose fleet is within `coop.allyJoinRange` (default `3000 su`, range
`700..10000`) gets a live join prompt and can:

- fly their own ship inside the same real-time battle (Shift follows the cursor, right mouse button
  raises the shield, and the arena carries no deployment screen);
- send their fleet as an **AI ally** against a side it is already hostile to, and watch the fight
  from the **observer seat** (camera only, no ship, no input).

The mirrored ships arrive with their owner's fit: weapons slot by slot, flux vents and capacitors,
permanent mods, ordinary hullmods, and in 0.3.0 the firing groups themselves - which slot sits in
which group 1-5 and whether that group autofires - so the number keys mean the same weapons on both
sides. A group left with no slot this install recognises is dropped, and the groups below it shift up
one, because the engine has no empty group in combat. Fighters/wings, modules and weapon magazines do
not travel in the campaign roster - inside a live battle the spawn stream carries the wings and the
per-weapon ammo with the ship state.

Losses are real: a ship destroyed in a shared battle is gone from its owner's fleet, and surviving
hull and CR are written back to the real ships. Post-battle, the owner can recover their destroyed
allied hulls through **Allied Wrecks**: each recovery costs supplies and returns the ship at 25%
hull, 15% CR and two fresh D-mods, exactly as vanilla recovery does. `coop.lootSplit=equal` pays the
partner half of each recovered hull's base value; `pilot-keeps` pays nothing.

**Connecting.** Only the host has to be reachable. The title-screen lobby and the launcher ask the
router to open the port over UPnP, then NAT-PMP, and write what happened to the log. Before the first
session the host can press Check connection in the launcher, which runs that same mapping and puts
the result on screen instead of in a log file, and the guest then presses the same button to find out
whether TCP and UDP reach the host at all. There is an optional lobby password; the launcher does not
generate one, so type your own or leave it empty for an open session. A dropped link is held for 60
seconds with a countdown on every screen, either player can add five minutes at a time up to half an
hour, and the session resumes where it stopped if the connection comes back. When a session is
refused or ends with a reason, you get a dialog naming the cause and the remedy.

**Saving.** Coordinated saves on every machine. The host's save is the campaign; a guest rejoins by
loading its co-op save, and the launcher names which save that is: character, level, save time and
folder. Load the wrong one and the mod says so in game and points at the right one. The host also
keeps a per-player save vault (`saves\coop_vault` by lobby player name): each guest's personal save
is streamed to the host on every save, and the host's lobby roster marks a player whose save is in
the vault with `[Save ✓]`.

**Reading the state.** A status line in a corner of the campaign screen shows role, session state,
who is pausing and why (`Paused · guest Artur · fighting "Pirate Cruiser"`), round trip, packet loss
and which transport your fleet positions travel over. Under it one row answers "where is my
partner" (`Artur · Al Gebbar · 1 240 su`, `Artur · Corvus · another system`, or `no data`), the
partner panel shows their supplies and daily drain, fuel against the tank with the per-light-year
cost, and cargo fill as a percentage (a sample older than five seconds reads `no data`), and a save
row reads `Save: partner saved` until your own save completes, then `Both saved - safe to quit`.
**F9** opens the game's own ship cards for the partner's fleet - hull, weapons, mods and CR - without
starting a battle. A
"Coop Session" page in the intel screen adds link history, what your partner measures from their
side, a log of everything that has gone wrong this session, the **Release partner's pause** button
while somebody else is holding the world, **Open Co-op Chat** and **Partner's Fleet**, and a
**Copy Report** button that puts the build, the game version, the mod list, the `COOP-*` codes seen
this session and the last log lines on the clipboard in one block. A "Coop Stats" page tallies the
campaign, and "Coop Options" holds the session rules and your own preferences.

**Watching each other.** Your partner's open dialog mirrors onto your screen read-only: the real
vanilla dialog at a station or sector object, a text mirror for fleet dialogs, player-owned screens and
dialogs with no world target. It
always closes - on Close/Esc, when their dialog ends, on disconnect, or after two seconds without an
update - and selecting an option is never forwarded to their world.

**Settings.** A "Coop Options" page in the intel screen: the host sets the session's rules and they
sync to every player, each player sets their own preferences, and the page writes them to your
settings file for you. Every shipped row is wired; there are no placeholder options.

## What does not work

The full list is in `docs/player/LIMITATIONS.md`. The ones worth knowing before you download:

- **Three or four players are the least-tested configuration.** `coop.maxGuests=1..3` is
  implemented and unit-tested, but most live play so far has been two-player. A relay session
  supports the same guest limit, but a live three-guest run through a real relay server has not
  been done yet.
- **Ambient coverage has limits.** Star-corona and pulsar flares remain local. Each player's own
  game rolls storm strikes, boosts and damage, and flash brightness can differ. Guest-created
  slipsurges stay local; Leviathan trail growth can lag behind the host.
- **Only supported abyssal content is copied.** Newly captured native rogue-object and dire-hint
  systems and hyperspace lights are supported; older uncaptured systems and other encounter
  creators are not. A guest exploring alone does not trigger new Host encounters. Sensor ghosts
  are local and the guest's cosmetic subset does not mirror the host's ghosts.
- **The Galatia Academy chain is the host's.** The host receives its rewards and the guest's entry
  points are removed. The Sindrian Diktat storyline and support fleet interactions remain unverified
  in co-op.
- **Contacts and their offers are local to each player; an accepted contact mission is mirrored
  read-only** (contact, deadline, reward, state, with no second payout), and a guest gets no
  person bounties of its own. System bounties come from the host.
- **Solo play is not supported with the mod enabled.** Difficulty is forced to Normal, the tutorial
  is skipped, and the career list gains a test start. Turn the mod off for solo campaigns.
- **The guest's save is co-op material,** not a solo campaign you can load later. Every save needs
  the mod from then on.
- **Fast forward becomes a toggle** rather than a hold for the duration of a session, at the engine's
  own 2x. Your setting is restored when the session ends.
- **Encryption is opt-in.** Plaintext TCP/UDP is the default. Set `coop.encryption=aes-gcm` with the
  same `coop.password` on every PC for AES-256-GCM frame encryption; the password alone is only a
  join gate, not encryption. A VPN is still the simplest way to protect a session end to end.
- **The Wingman Project is gone.** Its integration, option and installer offer were removed; joint
  battles are native and need no third-party mod.

## Accepted divergences

Places where the games legitimately read differently. None of these is a bug report.

- Bar offers are the same jobs from the same people at different tonnage and pay.
- A system can be remote-surveyed once by each player.
- Colony construction bars and shortage markers can read differently on the different screens until
  they converge, with the host's reading canonical.
- A pirate or Luddic Path base is built by whichever game found it, so players can see it named
  differently and orbiting differently. Its shop is shared.
- A commission is the host's: guests can buy the commission-gated military items while the host
  holds one, but the salary and the commission's bounties are the host's, and a guest cannot sign
  one of its own.
- The two campaign clocks drift apart structurally and the guest corrects continuously; the status
  line shows the gap once it reaches an hour of game time.

## Reporting a problem

Every player presses **Logs**, then **Save a bug report**, in the launcher, and attaches every zip.
That packs the logs before the next launch overwrites them, together with settings, the newest save
and a summary. In game, **Intel → Coop Session → Copy Report** is the same story in one paste: the
build, the game version, the mod list, the `COOP-*` codes seen this session and the last 80 log
lines, with password-looking values redacted. If the clipboard refuses, the page shows the text and
a button writes it to `starsector.log` between `COOP-REPORT-BEGIN` and `COOP-REPORT-END`.
Passwords are scrubbed from the packed settings and launch line; logs and saves are
copied without general redaction. One side's zip tells half the story, because a refusal is one
machine rejecting the other.

If a refusal dialog appeared, paste the `[COOP-DOCTOR]` line from each side into the report. For a
world mismatch, press F11 to mark it and include every view and what each player was doing.
`docs/player/REPORTING.md` has the rest, including what to send when the launcher itself will not run.

## License

CC BY-NC 4.0 for everyone except the game's developer. Use it, modify it, redistribute it and
build on it with credit; do not sell it or ship it inside anything sold. Fractal Softworks is
exempt from all of that: they may put any of this code into Starsector, sell the game with it, and
owe no credit. The forked engine classes in `coop-forks.jar` stay Fractal Softworks' property. Full
text in `LICENSE` at the repo root.

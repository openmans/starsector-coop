# What is and is not shared

Two Starsector installs, each running its own copy of the game engine, kept in agreement by messages
over the network. The host's engine is the authority. This page lists deliberate differences from
solo play and the preview features that still need in-game checking.

## The short list

- **Battles are shared natively.** Since 0.2.6 both players fly the same real-time battle on their
  own PCs — no extra mod needed. Whoever is engaged keeps piloting; the partner gets a live join
  prompt within `coop.allyJoinRange` (default `3000 su`) and can fly their own ship, or send their
  fleet as **AI allies** and watch the fight from an **observer seat**. Losses are real, and the
  owner can recover destroyed allied hulls afterwards. The Wingman Project is not used, not
  required, and not supported.
- **Ambient world synchronization is a preview.** Host slipstreams, floating hyperspace wrecks,
  supported abyssal encounters, lights and storm phases now reach the guest. Matching visuals and
  the full range of native storm effects still need in-game checking.
- **Sensor ghosts stay local.** The guest runs a restricted cosmetic subset; the host's ghosts are
  not mirrored. Star-corona and pulsar flares also remain local.
- **The Galatia Academy & Sindrian Diktat chains are host-driven.** Whitelisted `$ga*` / `$sd*`
  story flags replicate host-authoritatively (`STORY_STATE`); the contacts themselves stay
  per-player (each engine rolls its own roster and its own offers), accepted contact missions are
  mirrored as read-only Coop intel entries rather than recreated on the partner's side, and
  scripted quest dialogs run on the host.
- **Direct player trade & in-game chat are included.** Open **Intel → Coop Session** for direct
  two-phase atomic Trade (credits, cargo, ships) and the chat window (`F8` / `coop.chatKey`), alongside
  shared storage and jettisoned pods.

- **The chat is a window, not a dialog.** `F8` collapses or expands it; the campaign keeps ticking and
  the mouse keeps flying while it is open, so a message never pauses the world or takes the screen.
  Esc collapses it and keeps the draft, Up/Down walk the sent history. Collapsed the window is not
  drawn at all — no title bar, no counter, nothing over the map. It yields the keyboard to a vanilla
  dialog and to reconnects, desync dialogs and the lobby.
- **Chat lines carry clickable coordinates.** A line that knows a spot ends in `[Al Gebbar 1250, -340]`.
  Clicking a tail that names an entity lays in a course to it; clicking one that is only numbers puts
  the coordinates on the clipboard and says so in the feed. The campaign camera is deliberately not
  moved: the API has no "look here" call, so a mod that guessed would fight the player's own scroll.
- **A ping can be aimed with the mouse.** The `PING` button in the bottom-right corner (220 px up,
  clear of the campaign bar) arms a click mode: left-click anywhere on the map and the point
  (converted through the campaign viewport, with the system and the entity under the cursor) reaches
  the partner as a mark. Right-click or Esc leaves the mode, and it is capped at 30 pings a second.
  `F10` remains for "whatever you are pointing at" - the open dialog's target, your course, or your
  own fleet.
- **A guest's ping reaches every other guest.** With three or four players a guest's mark is sent
  to the host only, so the host relays it to every other guest and keeps the original author's name
  on the line.
- **The partner panel reads their economy, not yours.** Under the `COOP` line a small box shows the
  partner's supplies and daily drain, fuel against the tank with the per-light-year cost, and how
  full their holds are. The numbers come from their own engine (a sample every two seconds), and a
  sample older than five seconds reads `no data` instead of a stale figure. Starsector has no
  fuel-per-day figure, so the panel shows fuel per light year, which is the game's own measure.
- **One row says where the partner is, another says whether you both saved.** `Artur · Al Gebbar · 1 240 su`
  for the same system, `another system` where a distance would be a lie, `no data` when no mirror has
  arrived; all three read from the locally mirrored fleet, so nothing is sent for that row. After that,
  a save row reads `Save: you saved` / `Save: partner saved` and turns into `Both saved - safe to
  quit` once both sides have written a save in the current round. `F9` (or **Partner's Fleet** on the
  session page) opens the game's own ship cards for the partner's fleet - hull, weapons, mods, CR -
  without starting a battle; a partner in another system gets an explanatory line rather than an
  error.

- **The host's save is the campaign** (and embeds per-guest `coop.guestFleetSnapshots` for
  host-driven guest restoration via `GUEST_SNAPSHOT_RESTORE`). The guest's save still needs the mod
  and a host to be worth loading.
- **The title-screen lobby and the per-player save vault are part of the flow.** The green **CO-OP**
  button on Starsector's title screen opens the Host/Join lobby before a campaign, with UPnP/NAT-PMP
  port mapping; **F7** opens the same native dialog in a running campaign. The host keeps each
  guest's personal save in `saves\coop_vault` by lobby player name, and the lobby roster shows
  `[Save ✓]` when a player's save is present.
- **Rejoin by loading the co-op save,** never by starting a New Game on the same seed.
- **Turn the mod off for solo campaigns.** With it enabled the game is under co-op rules whether or
  not a session exists.
- **Up to 3 guests (`coop.maxGuests=1..3`, default `1`), optional encryption & relay.** The relay
  carries the same guest slots as a direct session: the host opens one relay connection per slot,
  a guest leaving frees its slot for a replacement, and a full room refuses with `lobby_full`.
  State updates ride TCP because UDP cannot traverse the relay. Plaintext
  TCP/UDP is the default for zero-config compatibility; set `coop.encryption=aes-gcm` (with a shared
  `coop.password`) for AES-256-GCM frame encryption, and `coop.relayAddress` (with
  `coop-launcher.jar --relay <port>`) for CGNAT relay without port forwarding.

---

## Battles

**Both players fly the same battle.** Whoever gets engaged starts it on their own PC. The other
games keep running: `coop.liveWorldInCombat=true` (the default) holds the shared world at 1x during a
battle instead of pausing it, so a partner can trade, travel, or join the fight; set it to `false` to
pause the campaign during battles. Interaction dialogs still pause both sides. The campaign map and
chat never pause, and `coop.pauseOnGuestScreens` (default `true`) controls the
vanilla guest screens. A partner within `coop.allyJoinRange` (default `3000 su`) gets a live join
prompt and can fly their own ship in the battle, or hand the fleet to the **AI allies** and watch the
fight from an **observer seat**. The coop layer keeps shared pause, `BATTLE_BEGIN/END` and the result reconciliation that
writes real damage and losses back to the owner's fleet. Guest-initiated battles run on the guest's
PC, and the host gets the same join prompt rather than a pause.

**Your fleet can join as an AI ally.** The toggle ability on your ability bar decides it: off, your
fleet is a mirror on your partner's screen and nothing pulls it in; on, your partner's encounters
pull it in the way a friendly patrol is pulled in, within the same 700 unit radius. The fleet AI
runs your ships and deploys what it wants, your flagship included. Your partner does not get a vote,
and neither do you once the fight starts.

**The ally joins only against a side your fleet is already hostile to.** This is vanilla's rule for
allies, not a co-op restriction: a player-faction fleet under AI control wants no part of a fight
against someone it is not hostile to. If your partner opens on a neutral independent trader, the
fight is solo even with your fleet next to it and the toggle on.

**Losses are real and one-way.** Ships destroyed in your partner's battle are removed from your
fleet, and the hull and CR the fight left your survivors at are written onto your real ships. You
get a line naming what you lost. The owner can then recover destroyed allied hulls through the
**Allied Wrecks** dialog after the battle: each recovery costs supplies and returns the ship at 25%
hull, 15% CR and two fresh D-mods, the same shape as vanilla recovery. With
`coop.lootSplit=equal` (the default) the recovering owner pays the partner half of the hull's base
value through the ordinary `CREDITS_GRANT` ledger; `pilot-keeps` pays nothing.

**The pilot keeps the spoils.** XP, salvage, credits and ship recoveries all go to the player who
fought, as vanilla does for a battle with allies. Kills your ships make count for your partner's
officers, not yours.

**Joining a partner's battle in real time makes you a pilot, not a commander.** You fly your own
ship inside their battle; the arena has no deployment screen and no reinforcements to spend, because
the fight is theirs to command. The hull you fly is a projection of the ship the fighting side has in
its engine, built here from the streamed variant rather than deployed from a fleet, so the mod opens
its controls explicitly: without that, vanilla treats the projection as "not ready for battle" and
answers every key with *controls locked*. Your other ships are flown by the AI on the fighting side,
and deploying reinforcements is the fighting player's call.

In the arena, **Shift follows the cursor** and the **right mouse button** raises the shield, as in
vanilla. **The left mouse button fires the selected weapon group at the cursor**, including a group
that is on autofire: while the trigger is held that group is flown manually, and it gets its autofire
back when you release. The arena's tactical bar and its command points belong to the placeholder fleet
that only exists to open the engine — there is no fleet here to give orders to, and the in-battle HUD
line says so rather than leaving the number to read as a bug.

**You can watch the battle as an observer.** Choose the AI-ally option in the join prompt: your
fleet fights under the fighting side's AI, and you enter the same arena with no seat of your own -
the camera follows the live ships and no input, not even pause or chat, is forwarded. The arena is
opened with the observer flag, so it never reports "ship not ready for battle" and never waits for a
seat that will not come.

**Your partner's dialogs open on your screen, read-only.** At a station, a market or a sector object
the mod opens the same vanilla dialog your partner is reading, with its option panel replaced by a
single Close: real text, real panels, no action. Fleet dialogs, the player-owned screens (trade,
fleet, refit, comm) and dialogs with no world target stay a text mirror, because
`FleetInteractionDialogPluginImpl.init()` starts a
battle and pulls the watching player's fleet into it before any option is pressed - showing that one
natively would drag you into their fight. The window always closes: Close or Esc, the moment your
partner's dialog ends, on disconnect, or when nothing about it has arrived for two seconds.

**What a mirrored ship carries.** The roster gives your partner your ships' hull, fitted weapons slot
by slot, flux vents and capacitors, permanent mods (D-mods, S-mods, built-ins), ordinary hullmods and
officers, and in 0.3.0 the firing groups too (which slot sits in group 1-5, and whether that group
autofires). It does not carry fighters/wings, modules or weapon magazines, so a mirrored carrier can
look complete and still differ under the hood; the fit is applied per slot, so a weapon the other
install does not know costs that one slot and nothing else, and a group left with no recognised slot is
dropped - the groups below it shift up one, because combat has no empty groups. Inside a live battle the spawn stream is richer: the ship's wings are spawned with it and each
weapon's remaining ammo is streamed with its state, so a piloted or spectated fight shows the real
magazines.

**Your partner gets a banner**, one when a battle starts, one when it ends, and one more if their
fleet was in it. The observer arena never interrupts Discord screen-sharing: it opens only when you
pick the AI-ally option.

## Saves

The host's save is the campaign. It carries the world, the colonies, the markets, and a record of
what the guest owned as of the last time the guest reported in.

The guest's save is co-op material only. It is not a solo campaign you can load later: the scripts
that generate the world are not in it, so opening it without a host is unsupported.

Both saves need the mod. Once a campaign has been played in co-op it cannot be loaded without the
mod enabled.

**When the host loads, the partner is taken to the same campaign's save.** The host's load ends the
session, so the mod tells the partner which campaign it just opened before the socket closes; the
partner's own save of that campaign is found in the save index and the load screen is opened with
that name on screen. The last click is the player's: Starsector has no programmatic save load, and
the mod's sandbox forbids the reflection that would reach one.

**Rejoining is by loading the co-op autosave, not by starting a New Game.** The mod writes a
coordinated autosave carrying the campaign's id. A fresh campaign on the same seed is refused,
because the host's campaign is already in flight and a brand new one is not it. There is an override
for the case where the guest's save is genuinely gone, and it costs the guest everything they had.

The launcher names the save to load, down to the character, the level, the save time and the folder,
so two campaigns' autosaves cannot be confused. Load a save from a different campaign, or one that
has never been in a co-op session, and the mod says so in game and names the right one; it is a
warning you close, not a refusal.

**The host keeps a per-player save vault.** Every time a guest saves, the guest packages that save
and streams it to the host, which stores it under the player's lobby name in
`<install>\saves\coop_vault\<name>.zip`; the host's lobby roster marks that player with `[Save ✓]`,
and starting the lobby sends that save back to a guest who needs it. The vault is a backup channel,
not a replacement for the coordinated save each player loads.

**A mod update can end a campaign in progress.** Save compatibility across releases is not promised,
because the co-op state written into a save is versioned with the code that wrote it. Unless a
release note says a save carries over, finish a campaign on the build you started it on. And update
together either way: the handshake compares the git commit baked into the jar, so one of you
updating alone refuses the session with `COOP-MODS`.

## Playing alone

Turn the mod off for solo campaigns. With it enabled the game is under co-op rules whether or not a
session exists, and three of those are visible immediately:

- Difficulty is forced to Normal and the difficulty question is never asked.
- The tutorial is skipped. The vanilla tutorial rewrites Galatia system state, which would pull two
  seed-locked campaigns apart.
- In Starsector dev mode only, the career list adds a sixth entry, "COOP TEST", that starts you in
  a Ziggurat with a million credits for quick testing. In normal play the five vanilla starts appear.

## Fast-forward

Fast-forward works and both clocks move together, but the mod switches Starsector to toggle mode for
the duration of a session, so Shift is a tap rather than a hold. Your own preference is restored when
the session ends. The campaign speed multiplier is also forced to 2, the engine default, on both
sides for the session, so a `campaignSpeedupMult` you raised in `settings.json` does not apply while
you are playing together.

Two edges to know about: leaving the campaign mid-session (exit to menu, load another save) leaves
toggle mode on until the next session ends or you restart the game, and opening the vanilla settings
menu during a session and clicking apply writes the forced value into your settings file. Neither
breaks anything; both explain a "my Shift became a toggle" surprise.

---

## Shared, per-player, and neither

**Shared.** Host-owned campaign state: NPC fleets, markets and their stock, colonies and their
industries, survey levels, explored ruins, salvaged wrecks, faction reputation, and the campaign
clock. Markets share four counters, not one: the open market, the black market, the military
submarket and the storage locker.

**Per-player.** Your fleet, your cargo, your credits, your officers, your skills. Credits are yours
alone until you send some: the Coop Options page has a Send credits row and that is the only thing
that moves money between you. The player who salvages keeps the loot; consuming a shared wreck
removes it from the other map. Survey data stays with the player who performed the survey.

**Shared bounties, mirrored contact missions.** Host person bounties and system bounties are
replicated to guests as co-op intel entries (`BOUNTY_SET`), and the guest's divergent local
`SystemBountyManager` is suppressed. Any vanilla person-bounty entries left over in an old guest save
are ended and removed on the first sync, because the guest's own `PersonBountyManager` no longer runs
and nothing would ever clear them. When a guest destroys a bounty target, the host settles the vanilla
bounty and pays the guest via `CREDITS_GRANT` before the battle reconciler despawns the fleet.

Contacts themselves — the roster, the offers inside a contact dialog and the negotiation — remain
local to each player, because each engine rolls its own. What does cross the wire is the visible
result of an accepted job: when either player takes a contact mission, a read-only Coop intel entry
appears in the partner's **Contacts** and **Missions** tabs with the contact, the deadline, the
reward and the current state. It updates when the mission completes or fails and disappears when the
owner's own intel entry goes. The mirror has no accept or abandon buttons and pays nothing on the
receiving side — the owner's engine already settled the reward — so the same job cannot be taken,
completed or paid twice. A guest that loaded the host's shared save begins with a copy of the
host's own mission list; the host recognises those copies by mission id and does not mirror them a
second time (the guest may still see those jobs in its own intel — they belong to the host, and the
mirror never attributes them to the guest). Nexerelin's own layer (agents, saboteurs, diplomacy,
invasions) is not synchronised; the mod only asks `isModEnabled("nexerelin")` and logs that it is
present.

**The Galatia Academy chain is the host's.** The chain and the missions it unlocks run on one
engine only, the host's, and their rewards go to the host. The mod enforces this on the guest: the
bar offer that introduces the Academy, the provost meeting at the station, the data core a survey
turns up, the relay message that can appear after day 600 and the Hamatsu recovery are all removed
on the guest's game, because the story flags and the places those missions create live in each game's own
memory and are not copied across. The guest can still dock at the Academy and ask about it. One-of-a-kind
finds in the shared world are a different matter: a derelict, a ruin, a cryosleeper or a one-time bar offer goes to whoever gets there first,
and the other player sees it taken.

The Sindrian Diktat storyline and support fleet interactions added in 0.98.5a have no dedicated
co-op synchronization. Their behavior across players remains unverified.

## Trading with each other

There **is** a trade screen between the two of you: `Intel → Coop Session → Trade with Partner`
opens a window where both sides put up credits, cargo and ships. It needs no docking and no shared
system: the offer travels over the session, so one of you can be at Jangala and the other in hyperspace.
Both sides lock an offer, then both confirm; each game then validates its own half against its own
fleet and applies it, and neither applies anything if the other side's validation or copy of the offer
disagrees (`coop.trade.CoopTradeSession`). Vanilla transfers still work alongside it — jettison a pod
and it appears on your partner's map for them to pick up.

**Storage is one locker, at every market that has one.** Whichever of you pays the 5000 credits opens
that market's storage for both, and from then on what one of you parks the other can take out. A ship
comes back the way it went in: refit, weapon groups, hull damage, modules. Two things follow from
sharing it. Each game bills its own monthly storage fee against the same contents, so one locker
costs two fees. And it is behind the same one-player-at-a-time lockout as the rest of the dock, so
you take turns.

**The black market and the military submarket are shared as well.** You buy from the same shelf your
partner does, refreshed from the host's game each time either of you docks, so what they bought is
gone when you get there. What a trade *causes* stays local: your smuggling suspicion, your odds of
being scanned, blueprints learned from a sale and the price impact of a big trade are each game's
own, so the two of you can read different suspicion strings at the same market.

**A commission is the host's, and both players are paid for it.** While the host holds one, the
guest can buy the commission-gated items at that faction's military submarket. The host's engine
pays the host the monthly stipend and the bounty for the host's own kills; the mod pays each guest
the same monthly stipend, and for a battle the guest fights it computes the bounty vanilla would
have paid for those kills before the destroyed fleets are reconciled, then pays it through the
ordinary `CREDITS_GRANT` ledger. The guest cannot sign or resign a commission of its own; those
dialog options are removed on the guest's game.

**Credits move from the Coop Options page.** Open the intel screen, Coop Options, the Send credits
block: type the amount into the field, press Send credits, confirm. The money leaves your account
when you press it and lands once on the other side, including when it was sent during a dropped
link, in which case it arrives with the rest of the queued traffic on the resume. If it can never be
delivered, because the session ended first or the game is closing, it is put back in your account
and the message feed says so.

One catch with pods. A pod is owned by whoever dropped it, and only that game runs its expiry timer.
If the pod expires while neither of you is in that system, the partner's copy is never told and stays
on their map, and it can still be looted. The other way round was worse: letting both games run the
timer deleted live pods out from under the player who had just dropped them.

## Talking to fleets

When a hostile fleet catches the guest, the guest gets the normal vanilla encounter on their own PC:
fight, try to disengage, spend the story point, or leave. Only a fight reaches the host, as the
reconciled result. A disengage does not, and does not need to: vanilla tells the pursuing fleet
nothing after a disengage either, and its pursuit patience decides whether it tries again. The one
difference is timing. Vanilla gives you about three seconds of grace after an encounter; the co-op
handoff waits fifteen before the same fleet can catch the guest again. A fleet the guest beat in
battle leaves the guest alone for about a day, as in vanilla.

A customs scan or inspection against the guest is the one dialog the host does drive. The host
notices the patrol's intent, tells the guest's game, and the guest resolves the scan against their
own cargo; the fine and the standing change are reported back.

Pirate and Pather fleets that spawn around the guest, in a system the host is not in, are placed at
the same distance vanilla keeps from the host. Vanilla only knows about one player; the mod applies
the same spacing to the guest.

## Divergences you will actually run into

**Colonies.** Both of you govern the same colonies under one faction. Only one of you can have the
colony screen open at a time: the second player to open it is bounced back to the intel tab with a
banner naming `colony management`, the same way two players cannot dock at one market at once. Walk
back in once the other player leaves.

Two things still do not line up. A construction bar can read differently on the two screens until the
industry finishes, at which point the lagging side is forced to completion; the drift never grows
past the gap between the two starts. And a colony's commodity shortage markers can disagree, because
each engine solves supply for the whole sector on its own schedule. The host's reading is the one to
trust.

The guest has no hostile-activity meter. Its own copy predicted nothing real, because the fleets it
would have spawned are suppressed, so the mod ends it. The co-op expedition warning, the one with a
countdown, is the entry that shows the fleets actually coming, on both screens.

**Bar offers.** The same offers appear for both of you, from the same people, for the same
commodities, at different tonnage and different pay. The wire carries the offer's seed and each game
sizes the numbers against the local fleet and the local market. Both of you completing the same job is
the point; both being quoted the same fee is not.

Two smaller effects on the same screen. An offer the host has already taken keeps showing on the
guest until the next pool update drops it, so an accept can come back "already taken". And a pirate or
Pather base rumour is generated locally on each side, which can shuffle the whole list into a
different order, so the two bars occasionally show different picks out of the same pool.

**Hidden bases share their shop, nothing else.** A pirate or Luddic Path base exists in the same star
system on both games, but each game builds its own copy: the name, the body it orbits and where in
the system it sits are all rolled per game, and only the base's size is copied from the host. The two
of you can be docked at "the same base" while sitting thousands of units apart on the map, next to
different planets. Only the market underneath is one shared thing: dock in turn and the second of you
sees the first's leftovers. A base carries an open market and a black market and nothing else, so
there is no storage locker to share there.

**Surveying.** A system can be remote-surveyed once by each of you, where a solo campaign allows one
sweep. The survey data commodity goes to whoever ran the survey; the other player gets the survey
level without the cargo. A survey contract completes and pays when the target reads fully surveyed,
without asking who did it, so a contract the guest is holding pays out when the host surveys the
planet. And either player entering a system marks its planets as seen on both maps.

**Ambient world preview.** The host now supplies seasonal slipstreams, Host-created slipsurges,
floating native hyperspace wrecks, supported abyssal encounters and lights. Leviathan trails update
in checkpoints, so growth can arrive late on the guest. Discovery remains local, and a slipsurge
created by the guest stays on that PC. Custom terrain and custom wreck or light plugins are outside
this synchronization.

**Weather.** The host supplies the hyperspace storm grid and storm phases. Each player's own game
still rolls the strikes, boosts and damage that affect their fleet; a mirrored fleet is not struck
again. Flash brightness can differ. Star-corona and pulsar flares remain independently generated.
Visual checks of shared storm phases and the full range of physical storm effects are still open.
Report a persistent phase or terrain mismatch rather than treating it as an expected difference.

**The abyss.** Newly captured native rogue-object and dire-hint systems and hyperspace lights are
replicated. Names and catalog labels can differ. Older systems without capture data, other encounter
creators and custom plugins are not copied. Exploring near the guest alone does not trigger new
Host abyssal encounters. Light rewards belong to the consuming player. If a native reward fails
partway through, automatic repetition is refused to avoid giving it twice; keep the save and both
logs when reporting it. Late replies after a session change and simultaneous Dweller interactions
still need checking.

**Sensor ghosts** are local effects. The guest gets only a restricted cosmetic subset that cannot
create real fleets or change shared weather or slipstreams. The host keeps its native ghosts, which
are not copied to the guest. Guest cosmetic activity restarts after loading, and its appearance still
needs in-game checking.

**Markets neither of you has visited recently** can drift apart, because Starsector rerolls shop stock
on save when the last roll is over 30 days old, and the two of you save at different moments. Docking
converges them. Right after a guest opens a market, mercenary captains and their levels can differ for
the second or two before the host's snapshot lands.

**Two abilities behave slightly differently for the guest.** An interdiction pulse the guest fires
charges its reputation cost when the charge-up starts rather than when the pulse lands, and only for
the fleets the guest's own game could see at the time. And a distress call the guest makes brings the
responding fleet in near the host, though it does route to the right system.

## Clocks

The two campaign clocks are not identical to the second. Starsector advances its calendar in whole
seconds per frame, so two machines drift apart structurally even at the same speed. The guest corrects
itself continuously and the status line shows the gap once it reaches an hour of game time.

Running both games on one PC has its own version of this: Starsector caps its per-frame step, so a
background window that is still visible runs its clock slow and looks from the other side like the
other client running fast. Keep both windows visible and the drift pulls back together within a
minute.

Minimising a window is a harder stop than a slow clock: that game stops advancing frames entirely,
and the other side hears nothing from it. After about 15 seconds of silence the other side declares
the link dead: a guest sees `Connection to <name> lost`, a host sees the `disconnected, holding the
game` dialog, and either way its world is held paused (see "When the link drops" in `CONNECT.md`).
Restoring the window resumes the stalled game on its own within a few seconds, with nothing rolled
back. This holds for either role: a minimised host stalls the guest's session and a minimised guest
stalls the host's. Fullscreen is where it was observed; whether windowed mode avoids it is untested.

## Networking

Traffic is plaintext by default. Message payloads are readable by anyone on the path between you.
The lobby password stops strangers from joining an open port; it is a gate, not encryption. Set
`coop.encryption=aes-gcm` with the same `coop.password` on every PC to seal every TCP frame and UDP
datagram with AES-256-GCM (`CoopTransportCodec`); a plaintext frame on an encrypted transport, or
the reverse, is refused. A VPN (see `CONNECT.md`, tier 0) remains the simplest way to encrypt the
whole path.

Up to 3 guests (`coop.maxGuests=1..3`, default `1`). The wire format and the gameplay side support
all three; `coop.maxGuests=2..3` enables three- and four-player sessions, and live 3–4 player smoke
testing is the least-exercised configuration. A relayed session carries the same guest limit: the
host opens one relay connection per guest slot, a guest leaving frees its slot for a replacement, and
state updates ride TCP because UDP cannot traverse the relay. A live three-guest run through a real
relay server has not been done yet; the relay's room rules and the three-guest transport are unit-
and integration-tested.

A minimised window looks like the link going dead, not the clock running slow. See Clocks, above.

The 60 second reconnect wait, and every five-minute extension of it up to the thirty minute ceiling,
ends for whoever clears the lobby password first. The host runs the password gate on an incoming
hello and nothing else: it does not check that the client knocking is the partner who dropped. With
no `coop.password` set that means anyone who can reach the port while the countdown is on screen.

If the host's game crashes rather than exits, the port mapping it asked the router for outlives it.
Most routers expire it within the hour. At the next launch the mod hits the conflict, asks the router
who owns that external port, and deletes the entry only when the router names this machine; a port
held by another device is reported and left alone, and you pick a different `coop.hostPort`. A router
that refuses timed leases keeps the port open until you next start the game. The mod never maps any
port for the Wingman Project: that integration was removed, and only `coop.hostPort`
(TCP+UDP) is forwarded.

## The launcher

**Windows only in this release.** `Coop Launcher.cmd` is a Windows batch file that starts
`jre\bin\javaw.exe`, a Windows executable at a Windows path. A Mac or Linux install starts the game
from a shell script that carries the classpath inline, and none of that was tested here. Those
players set connection values in `saves\common\coop_options.json.data` or use `-D` properties, and
make the classpath and enabled-mod edits by hand. `INSTALL.md` section 9 covers the settings.

**It edits two install files, and only when you press Fix.** The two things that have to be right
and are outside the mod's reach are the classpath entry in `vmparams` and the mod tick in
`enabled_mods.json`. The launcher reads both, and when one is wrong the red row carries a Fix button
that makes the exact edit described in `INSTALL.md`: `vmparams` is backed up to `vmparams.backup`
first and rewritten as the same single line with the entry moved to the front, and `enabled_mods.json`
gains `coop` with the other mods left in their order. An install under Program Files may refuse the
write; the launcher then offers to restart itself as administrator, and if you decline it shows the
manual edit instead. Beyond those two, it writes settings under `saves\common` and
`coop-launcher.log` in the mod folder.

**The invite carries the password in clear text.** The `pw=` part of that one line is the password
itself, so whatever you send the line through can read it. Send it the way you would send a password.
The guest can read it out of their own launcher afterwards, which is the point.

**Look up asks an outside service.** Finding your public address means asking a
machine on the Internet what address your packets arrive from; the launcher asks `api.ipify.org`, and
`icanhazip.com` if the first does not answer. That service learns your IP address, which it would
also learn from any web page you open. If you would rather not, leave the button alone and type the
address in yourself. The update check asks GitHub for the latest stable release when the window
opens; it does not offer prereleases such as this preview. Connection checks also contact your
router and the selected peer.

**A green Check connection is not a promise the session will start.** It proves the port is reachable
and that the thing answering is the co-op launcher. Mod lists, versions and seeds are compared later,
by the games, at connect.

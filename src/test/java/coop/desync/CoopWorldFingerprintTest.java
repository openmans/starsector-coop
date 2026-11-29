package coop.desync;

import coop.desync.CoopWorldFingerprint.Colony;
import coop.desync.CoopWorldFingerprint.Fingerprint;
import coop.desync.CoopWorldFingerprint.NpcFleetCount;
import coop.desync.CoopWorldFingerprint.Reputation;
import coop.desync.CoopWorldFingerprint.WorldState;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R4-2: pins the determinism of {@link CoopWorldFingerprint}. The wire contract is one 64-character
 * hex digest, so the only thing that can silently break it is a change in the canonical form: an
 * unsorted list, a locale-dependent number, a field added to one component and not the other. These
 * tests hold every one of those down, and the golden digests make a format change a test failure
 * rather than two peers that quietly stop agreeing.
 */
class CoopWorldFingerprintTest {

    private static WorldState sample() {
        return new WorldState("206-3-18T14",
                List.of(new Colony("Alpha", 5, List.of("population", "heavyindustry", "spaceport")),
                        new Colony("Beta", 4, List.of("population"))),
                List.of(new Reputation("hegemony", -12), new Reputation("pirates", -45)),
                List.of(new NpcFleetCount("pirates", 3)));
    }

    @Test
    void canonicalStringIsExactAndSorted() {
        WorldState shuffled = new WorldState("206-3-18T14",
                List.of(new Colony("Beta", 4, List.of("population")),
                        new Colony("Alpha", 5, List.of("spaceport", "population", "heavyindustry"))),
                List.of(new Reputation("pirates", -45), new Reputation("hegemony", -12)),
                List.of(new NpcFleetCount("pirates", 3)));

        assertEquals("coop-world-v1\n"
                        + "time=206-3-18T14\n"
                        + "colony=Alpha|5|heavyindustry,population,spaceport\n"
                        + "colony=Beta|4|population\n"
                        + "rep=hegemony|-12\n"
                        + "rep=pirates|-45\n"
                        + "npc=pirates|3\n",
                CoopWorldFingerprint.canonicalString(shuffled));
        assertEquals(CoopWorldFingerprint.canonicalString(sample()),
                CoopWorldFingerprint.canonicalString(shuffled));
    }

    @Test
    void fingerprintMatchesGoldenDigests() {
        Fingerprint fingerprint = CoopWorldFingerprint.of(sample());

        assertEquals("9858d4cad06b1e0c3857dc6efab8b4eff2f10f92b32c65ae76db95e2b5f57901",
                fingerprint.hash(), "the whole canonical string");
        assertEquals("2bae16b8f09ce02d1eea1367e0340ae8fb7108131012010f7c1fa2c9d272087f",
                fingerprint.day());
        assertEquals("e6453d34317b9af5895df9e74f9904cc56237f2cb5965c619f4fba9a7c9f37d3",
                fingerprint.colonies());
        assertEquals("8c53f53ede5bd57c96f266c9e4b344d45c3e4a9964066f7f08e3531bf71353e9",
                fingerprint.reputation());
        assertEquals("2d190a431ec4bc06d39e8c730de8987e0edd593d07119f975656776f1615d3cb",
                fingerprint.npc());
    }

    @Test
    void emptyWorldHasAStableGoldenHash() {
        Fingerprint empty = CoopWorldFingerprint.of(WorldState.empty());

        assertEquals("69f9f743d9241393972403f221d6ed5f14e4f948007d5c190c65d6287e2d1e2c",
                empty.hash());
        assertEquals(empty, CoopWorldFingerprint.of(new WorldState(null, null, null, null)),
                "a null capture is the same empty world");
    }

    @Test
    void orderAndDuplicatesDoNotChangeTheFingerprint() {
        List<Reputation> reps = new ArrayList<>(sample().reputation());
        Collections.reverse(reps);
        List<NpcFleetCount> npc = List.of(new NpcFleetCount("pirates", 2),
                new NpcFleetCount("pirates", 1));
        WorldState reordered = new WorldState("206-3-18T14",
                List.of(new Colony("Beta", 4, List.of("population")),
                        new Colony("Alpha", 5, List.of("spaceport", "heavyindustry", "population"))),
                reps, npc);

        assertEquals(CoopWorldFingerprint.of(sample()), CoopWorldFingerprint.of(reordered),
                "two captures of the same world must agree regardless of list order or a double append");
    }

    @Test
    void everyFieldChangesTheHashAndItsOwnComponent() {
        Fingerprint base = CoopWorldFingerprint.of(sample());

        WorldState otherDay = new WorldState("206-3-18T15", sample().colonies(),
                sample().reputation(), sample().npcFleets());
        assertComponentChanges(base, CoopWorldFingerprint.of(otherDay),
                CoopWorldFingerprint.COMPONENT_DAY);

        WorldState otherColonyName = new WorldState("206-3-18T14",
                List.of(new Colony("Alpha Prime", 5, List.of("population", "heavyindustry", "spaceport")),
                        new Colony("Beta", 4, List.of("population"))),
                sample().reputation(), sample().npcFleets());
        assertComponentChanges(base, CoopWorldFingerprint.of(otherColonyName),
                CoopWorldFingerprint.COMPONENT_COLONIES);

        WorldState otherColonySize = new WorldState("206-3-18T14",
                List.of(new Colony("Alpha", 6, List.of("population", "heavyindustry", "spaceport")),
                        new Colony("Beta", 4, List.of("population"))),
                sample().reputation(), sample().npcFleets());
        assertComponentChanges(base, CoopWorldFingerprint.of(otherColonySize),
                CoopWorldFingerprint.COMPONENT_COLONIES);

        WorldState otherIndustry = new WorldState("206-3-18T14",
                List.of(new Colony("Alpha", 5, List.of("population", "heavyindustry")),
                        new Colony("Beta", 4, List.of("population"))),
                sample().reputation(), sample().npcFleets());
        assertComponentChanges(base, CoopWorldFingerprint.of(otherIndustry),
                CoopWorldFingerprint.COMPONENT_COLONIES);

        WorldState otherRep = new WorldState("206-3-18T14", sample().colonies(),
                List.of(new Reputation("hegemony", -11), new Reputation("pirates", -45)),
                sample().npcFleets());
        assertComponentChanges(base, CoopWorldFingerprint.of(otherRep),
                CoopWorldFingerprint.COMPONENT_REPUTATION);

        WorldState otherNpc = new WorldState("206-3-18T14", sample().colonies(),
                sample().reputation(), List.of(new NpcFleetCount("pirates", 4)));
        assertComponentChanges(base, CoopWorldFingerprint.of(otherNpc),
                CoopWorldFingerprint.COMPONENT_NPC);
    }

    @Test
    void reputationIsRoundedToHundredths() {
        assertEquals(0, CoopWorldFingerprint.roundReputation(0f));
        assertEquals(12, CoopWorldFingerprint.roundReputation(0.1234f));
        assertEquals(13, CoopWorldFingerprint.roundReputation(0.125f));
        assertEquals(-12, CoopWorldFingerprint.roundReputation(-0.1234f));
        assertEquals(100, CoopWorldFingerprint.roundReputation(1f));
        assertEquals(-100, CoopWorldFingerprint.roundReputation(-1f));
        assertEquals(0, CoopWorldFingerprint.roundReputation(Float.NaN));
        assertEquals(0, CoopWorldFingerprint.roundReputation(Float.POSITIVE_INFINITY));
    }

    @Test
    void firstDifferenceNamesTheEarliestChangedComponent() {
        Fingerprint base = CoopWorldFingerprint.of(sample());
        Fingerprint dayAndColonies = CoopWorldFingerprint.of(new WorldState("206-3-19T14",
                List.of(new Colony("Gamma", 3, List.of("population"))),
                sample().reputation(), sample().npcFleets()));
        assertEquals(CoopWorldFingerprint.COMPONENT_DAY,
                CoopWorldFingerprint.firstDifference(base, dayAndColonies, true));

        Fingerprint coloniesAndRep = CoopWorldFingerprint.of(new WorldState("206-3-18T14",
                List.of(new Colony("Gamma", 3, List.of("population"))),
                List.of(new Reputation("hegemony", 50)), sample().npcFleets()));
        assertEquals(CoopWorldFingerprint.COMPONENT_COLONIES,
                CoopWorldFingerprint.firstDifference(base, coloniesAndRep, true));

        Fingerprint repAndNpc = CoopWorldFingerprint.of(new WorldState("206-3-18T14",
                sample().colonies(), List.of(new Reputation("hegemony", 50)),
                List.of(new NpcFleetCount("pirates", 9))));
        assertEquals(CoopWorldFingerprint.COMPONENT_REPUTATION,
                CoopWorldFingerprint.firstDifference(base, repAndNpc, true));

        Fingerprint npcOnly = CoopWorldFingerprint.of(new WorldState("206-3-18T14",
                sample().colonies(), sample().reputation(), List.of(new NpcFleetCount("pirates", 9))));
        assertEquals(CoopWorldFingerprint.COMPONENT_NPC,
                CoopWorldFingerprint.firstDifference(base, npcOnly, true));
        assertNull(CoopWorldFingerprint.firstDifference(base, npcOnly, false),
                "different systems make an NPC-only difference expected, not a desync");
        assertNull(CoopWorldFingerprint.firstDifference(base, base, true));
    }

    @Test
    void componentHashesAreIndependent() {
        Fingerprint base = CoopWorldFingerprint.of(sample());
        Fingerprint otherDay = CoopWorldFingerprint.of(new WorldState("206-3-18T15",
                sample().colonies(), sample().reputation(), sample().npcFleets()));

        assertEquals(base.colonies(), otherDay.colonies());
        assertEquals(base.reputation(), otherDay.reputation());
        assertEquals(base.npc(), otherDay.npc());
        assertNotEquals(base.day(), otherDay.day());
        assertNotEquals(base.hash(), otherDay.hash());
    }

    @Test
    void newlineInANameCannotInjectACanonicalLine() {
        WorldState injected = new WorldState("206-3-18T14",
                List.of(new Colony("Alpha\nrep=pirates|0", 5, List.of())),
                List.of(), List.of());

        String canonical = CoopWorldFingerprint.canonicalString(injected);
        assertEquals(1, canonical.lines().filter(line -> line.startsWith("colony=")).count());
        assertFalse(canonical.contains("\nrep=pirates|0"));
    }

    private static void assertComponentChanges(Fingerprint base, Fingerprint changed, String component) {
        assertNotEquals(base.hash(), changed.hash(), component + " must change the total hash");
        String difference = CoopWorldFingerprint.firstDifference(base, changed, true);
        assertEquals(component, difference, "the first differing component");
        assertTrue(List.of(CoopWorldFingerprint.COMPONENT_DAY,
                        CoopWorldFingerprint.COMPONENT_COLONIES,
                        CoopWorldFingerprint.COMPONENT_REPUTATION,
                        CoopWorldFingerprint.COMPONENT_NPC).contains(difference));
    }
}

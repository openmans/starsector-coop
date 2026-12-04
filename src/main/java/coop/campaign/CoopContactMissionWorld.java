package coop.campaign;

import java.util.ArrayList;
import java.util.List;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.fs.starfarer.api.campaign.comm.IntelManagerAPI;

import coop.ui.CoopContactMissionIntel;
import coop.util.CoopLog;

/**
 * The engine half of the contact-mission mirror: adds, updates and removes
 * {@link CoopContactMissionIntel} entries in this client's intel manager.
 *
 * <p>There is deliberately no identity map. A map from mission id to intel object would have to be
 * kept true across a save, a load and a session edge, and every entry in it could outlive the object
 * it points at (a manager removal, the entry's own staleness timer). The live entries are re-read
 * from the intel manager instead — a handful of items — which makes the reconciler self-healing: a
 * dead entry is simply absent and gets re-added from the next record.
 *
 * <p>Every method is best-effort and logs instead of throwing: a mirror is not worth a campaign
 * crash, and the sender will keep re-describing its state (eventually through {@code CONTACT_SYNC}).
 */
public final class CoopContactMissionWorld {

    /** Current mirrored entries, newest manager order, excluding ones already ending. */
    public List<CoopContactMissionIntel> entries() {
        List<CoopContactMissionIntel> found = new ArrayList<>();
        IntelManagerAPI intel = intelManager();
        if (intel == null) {
            return found;
        }
        try {
            List<IntelInfoPlugin> items = intel.getIntel(CoopContactMissionIntel.class);
            if (items == null) {
                return found;
            }
            for (IntelInfoPlugin item : items) {
                if (item instanceof CoopContactMissionIntel entry
                        && !entry.isEnding() && !entry.isEnded()) {
                    found.add(entry);
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopContactMissionWorld.class,
                    "Failed to read mirrored contact mission intel", ex);
        }
        return found;
    }

    /** Adds the record, or updates the entry with the same (owner, mission) identity. */
    public boolean upsert(CoopContactMission record) {
        if (record == null) {
            return false;
        }
        IntelManagerAPI intel = intelManager();
        if (intel == null) {
            return false;
        }
        try {
            for (CoopContactMissionIntel entry : entries()) {
                if (sameIdentity(entry, record)) {
                    entry.update(record);
                    return true;
                }
            }
            intel.addIntel(new CoopContactMissionIntel(record), false);
            return true;
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopContactMissionWorld.class,
                    "Failed to mirror contact mission " + record.missionId(), ex);
            return false;
        }
    }

    /** Removes the entry with this identity, if present. */
    public boolean remove(String missionId, String ownerPlayerId) {
        IntelManagerAPI intel = intelManager();
        if (intel == null) {
            return false;
        }
        boolean removed = false;
        try {
            for (CoopContactMissionIntel entry : entries()) {
                if (entry.missionId().equals(CoopDelimited.normalize(missionId))
                        && entry.ownerPlayerId().equals(CoopDelimited.normalize(ownerPlayerId))) {
                    entry.endImmediately();
                    intel.removeIntel(entry);
                    removed = true;
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopContactMissionWorld.class,
                    "Failed to remove mirrored contact mission " + missionId, ex);
        }
        return removed;
    }

    /** Session teardown: every mirrored entry goes, so none survives into a solo load. */
    public int clearAll() {
        IntelManagerAPI intel = intelManager();
        if (intel == null) {
            return 0;
        }
        int cleared = 0;
        try {
            for (CoopContactMissionIntel entry : entries()) {
                entry.endImmediately();
                intel.removeIntel(entry);
                cleared++;
            }
        } catch (RuntimeException | LinkageError ex) {
            CoopLog.warn(CoopContactMissionWorld.class,
                    "Failed to clear mirrored contact mission intel", ex);
        }
        return cleared;
    }

    /** Keeps every live mirrored entry from self-expiring while the session is up. */
    public void touchAll() {
        for (CoopContactMissionIntel entry : entries()) {
            entry.touch();
        }
    }

    public static boolean sameIdentity(CoopContactMissionIntel entry, CoopContactMission record) {
        return entry != null && record != null
                && entry.missionId().equals(record.missionId())
                && entry.ownerPlayerId().equals(record.ownerPlayerId());
    }

    private static IntelManagerAPI intelManager() {
        SectorAPI sector = Global.getSector();
        return sector == null ? null : sector.getIntelManager();
    }
}

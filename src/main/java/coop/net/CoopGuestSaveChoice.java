package coop.net;

/**
 * Which save the host hands a guest at launch: the guest's own from the host's Player Vault
 * ({@code ownSave=true}) or the host's shared campaign save ({@code ownSave=false}) — and, when
 * neither exists, an explicit "nothing" instead of a silent fall-through.
 *
 * <p>Pure so the choice is unit-testable; the bytes, the vault and the ZIP packaging live in
 * {@code CoopTitleScreenBridge} and stay out of it. The distinction matters downstream: a guest that
 * receives the host's save must have its own fleet restored from the snapshot inside it, while a
 * guest that receives its own save already owns its fleet and must not be overwritten.
 */
public final class CoopGuestSaveChoice {

    /** What the guest is about to load. */
    public enum Kind {
        /** The guest's own save, from the host's vault. */
        PERSONAL,
        /** The host's campaign save; the guest adopts its world and its fleet is restored separately. */
        HOST_SHARED,
        /** Nothing to send: the guest joins without a save and the host should say why. */
        NONE
    }

    /**
     * @param kind   what is being sent
     * @param reason a short greppable explanation, always set
     */
    public record Choice(Kind kind, String reason) {

        public Choice {
            kind = kind == null ? Kind.NONE : kind;
            reason = reason == null ? "" : reason;
        }

        public boolean present() {
            return kind != Kind.NONE;
        }

        /** True for a personal save only: the flag that rides {@code SAVE_BEGIN}. */
        public boolean ownSave() {
            return kind == Kind.PERSONAL;
        }
    }

    private CoopGuestSaveChoice() {
    }

    /**
     * @param personalSaveAvailable the host's vault holds a ZIP for this guest
     * @param hostSaveAvailable     the host has a campaign save it can package and share
     */
    public static Choice choose(boolean personalSaveAvailable, boolean hostSaveAvailable) {
        if (personalSaveAvailable) {
            return new Choice(Kind.PERSONAL, "personal-save-in-host-vault");
        }
        if (hostSaveAvailable) {
            return new Choice(Kind.HOST_SHARED, "no-personal-save: sharing the host's campaign save");
        }
        return new Choice(Kind.NONE, "no-personal-save and the host has no campaign save to share");
    }
}

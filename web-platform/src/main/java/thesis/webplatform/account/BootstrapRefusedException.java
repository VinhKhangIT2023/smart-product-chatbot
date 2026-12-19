package thesis.webplatform.account;

public final class BootstrapRefusedException extends RuntimeException {
    public BootstrapRefusedException() { super("BOOTSTRAP_REFUSED: marker, ADMIN or email already exists; use normal account flows."); }
}

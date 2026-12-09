/** Convenience launcher for Backend-C on port 9003. */
public final class BackendC {
    public static void main(String[] args) {
        BackendServer.main(new String[]{"--name", "Backend-C", "--port", "9003"});
    }
}

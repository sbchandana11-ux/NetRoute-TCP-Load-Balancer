/** Convenience launcher for Backend-A on port 9001. */
public final class BackendA {
    public static void main(String[] args) {
        BackendServer.main(new String[]{"--name", "Backend-A", "--port", "9001"});
    }
}

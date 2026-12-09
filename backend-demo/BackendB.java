/** Convenience launcher for Backend-B on port 9002. */
public final class BackendB {
    public static void main(String[] args) {
        BackendServer.main(new String[]{"--name", "Backend-B", "--port", "9002"});
    }
}

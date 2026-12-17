package box.dicts.app.data;

// Each arm has a remote watchdog; no notification contents cross this interface.
interface IIslandGate {
    boolean arm(int uid) = 1;
    boolean restore() = 2;
    void destroy() = 16777114; // Shizuku lifecycle transaction
}

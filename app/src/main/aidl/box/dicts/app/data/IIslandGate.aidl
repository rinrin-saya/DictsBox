package box.dicts.app.data;

// Each arm has a remote watchdog; no notification contents cross this interface.
interface IIslandGate {
    boolean arm(int uid);
    boolean restore();
    void destroy();
}

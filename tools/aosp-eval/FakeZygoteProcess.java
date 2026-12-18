public class FakeZygoteProcess extends android.os.ZygoteProcess {
    public FakeZygoteProcess() { super(); }
    @Override public void bootCompleted() {
        System.out.println("SystemServerProbe: FakeZygoteProcess.bootCompleted noop");
        System.out.flush();
    }
}

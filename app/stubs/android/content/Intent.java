package android.content;
public class Intent {
    public static final String EXTRA_INTENT = "android.intent.extra.INTENT";
    public static final int FLAG_ACTIVITY_NEW_TASK = 0x10000000;
    public Intent(String action) { throw new RuntimeException("stub"); }
    public Intent(String action, android.net.Uri uri) { throw new RuntimeException("stub"); }
    public static final String ACTION_VIEW = "android.intent.action.VIEW";
    public Intent setPackage(String p) { throw new RuntimeException("stub"); }
    public Intent addFlags(int f) { throw new RuntimeException("stub"); }
    public int getIntExtra(String name, int def) { throw new RuntimeException("stub"); }
    public String getStringExtra(String name) { throw new RuntimeException("stub"); }
    public <T> T getParcelableExtra(String name, Class<T> clazz) { throw new RuntimeException("stub"); }
}

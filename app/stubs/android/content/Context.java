package android.content;
public abstract class Context {
    public static final int RECEIVER_NOT_EXPORTED = 4;
    public Object getSystemService(String name) { throw new RuntimeException("stub"); }
    public SharedPreferences getSharedPreferences(String name, int mode) { throw new RuntimeException("stub"); }
    public android.content.pm.PackageManager getPackageManager() { throw new RuntimeException("stub"); }
    public String getPackageName() { throw new RuntimeException("stub"); }
    public Intent registerReceiver(BroadcastReceiver r, IntentFilter f, int flags) { throw new RuntimeException("stub"); }
    public void unregisterReceiver(BroadcastReceiver r) { throw new RuntimeException("stub"); }
    public void startActivity(Intent i) { throw new RuntimeException("stub"); }
    public String getString(int id) { throw new RuntimeException("stub"); }
    public String getString(int id, Object... a) { throw new RuntimeException("stub"); }
    public int getColor(int id) { throw new RuntimeException("stub"); }
    public android.content.res.Resources getResources() { throw new RuntimeException("stub"); }
    public ContentResolver getContentResolver() { throw new RuntimeException("stub"); }
    public int checkSelfPermission(String permission) { throw new RuntimeException("stub"); }
}

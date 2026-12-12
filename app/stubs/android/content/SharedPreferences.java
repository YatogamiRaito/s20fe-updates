package android.content;
public interface SharedPreferences {
    long getLong(String k, long d);
    boolean getBoolean(String k, boolean d);
    Editor edit();
    interface Editor { Editor putLong(String k, long v); Editor putBoolean(String k, boolean v); void apply(); }
}

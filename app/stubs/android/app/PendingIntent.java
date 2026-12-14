package android.app;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
public final class PendingIntent {
    public static final int FLAG_UPDATE_CURRENT = 0x08000000;
    public static final int FLAG_MUTABLE = 0x02000000;
    public static PendingIntent getBroadcast(Context c, int code, Intent i, int flags) { throw new RuntimeException("stub"); }
    public IntentSender getIntentSender() { throw new RuntimeException("stub"); }
}

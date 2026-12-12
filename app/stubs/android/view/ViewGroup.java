package android.view;
public abstract class ViewGroup extends View {
    public ViewGroup(android.content.Context c) { super(c); }
    public void addView(View v) { throw new RuntimeException("stub"); }
    public void addView(View v, LayoutParams p) { throw new RuntimeException("stub"); }
    public static class LayoutParams {
        public static final int MATCH_PARENT = -1, WRAP_CONTENT = -2;
        public LayoutParams(int w, int h) { throw new RuntimeException("stub"); }
    }
}

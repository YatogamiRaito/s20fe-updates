package android.content.pm;
public abstract class PackageManager {
    public static class NameNotFoundException extends Exception { }
    public PackageInfo getPackageInfo(String packageName, int flags) throws NameNotFoundException { throw new RuntimeException("stub"); }
    public PackageInstaller getPackageInstaller() { throw new RuntimeException("stub"); }
}

# Name-based JNI entry points, callbacks and result constructor.
-keep class io.github.davidpp.twopassdictation.Pass {
    private native void stream();
    private short[] next();
    private boolean caughtUp();
    private java.lang.String decode(short[]);
    private void publish(java.lang.String,boolean);
}
-keep class io.github.davidpp.twopassdictation.Transcript {
    private native *** combine(...);
}
-keep class io.github.davidpp.twopassdictation.Transcript$Snapshot {
    <init>(java.lang.String,int[],boolean);
}

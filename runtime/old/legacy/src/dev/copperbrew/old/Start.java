package dev.copperbrew.old;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;

/** The start of an engine whose loader is LaunchWrapper's: in bridge mode stdout carries the bridge's messages, and all else written there goes to stderr. */
public final class Start {
    /** Where the bridge's messages go. */
    public static final PrintStream OUT = new PrintStream(new FileOutputStream(FileDescriptor.out), true);

    private Start() {
    }

    public static void main(String[] args) {
        if (Boolean.getBoolean("copperbrew.bridge")) {
            System.setOut(System.err);
        }
        net.minecraft.launchwrapper.Launch.main(args);
    }
}

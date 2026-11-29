package com.jeopardy.platform;

import java.io.PrintStream;
import java.util.function.Function;

/** Lets tests in other packages call the command line without System.exit. */
public final class PlatformToolsAccess {

    private PlatformToolsAccess() {
    }

    public static int run(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        return PlatformTools.run(args, out, err, env);
    }
}

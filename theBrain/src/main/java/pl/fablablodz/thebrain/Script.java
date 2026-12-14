package pl.fablablodz.thebrain;

import java.io.IOException;

/** A series of robot actions. */
@FunctionalInterface
public interface Script {

    void run(Robot robot) throws IOException;
}

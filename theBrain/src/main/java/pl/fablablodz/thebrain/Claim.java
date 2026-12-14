package pl.fablablodz.thebrain;

/**
 * A cell that a job is going to take a disc from (TAKE) or put a disc on (PUT).
 * A job claims its cells when it is accepted, so no other job can use them meanwhile.
 *
 * color: for TAKE, the color the disc must have (null = any);
 *        for PUT, the color of the disc that will be put there
 *        (null = the color of the disc taken by the same job).
 */
public record Claim(int col, int row, Role role, String color) {

    public enum Role { TAKE, PUT }

    public static Claim take(int col, int row, String color) {
        return new Claim(col, row, Role.TAKE, color);
    }

    public static Claim put(int col, int row, String color) {
        return new Claim(col, row, Role.PUT, color);
    }
}

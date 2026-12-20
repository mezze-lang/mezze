import org.graalvm.polyglot.*;
public class Bench {
    public static void main(String[] a) {
        String mode = a[0]; long n = Long.parseLong(a[1]); int reps = Integer.parseInt(a[2]);
        try (Context c = Context.newBuilder("repro").allowExperimentalOptions(true).build()) {
            Source s = Source.create("repro", mode + " " + n);
            Value fn = c.eval(s);  // Driver target executes on eval; reparse each rep is cached by source
            for (int r = 0; r < reps; r++) {
                long t0 = System.nanoTime();
                Value v = c.eval(s);
                long dt = System.nanoTime() - t0;
                System.out.printf("%s rep %d: %.1f ns/yield (sum=%s)%n", mode, r, (double) dt / n, v);
            }
        }
    }
}

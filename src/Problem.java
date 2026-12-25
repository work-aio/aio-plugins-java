/** Something that the user is told, without the place in the code where it was noticed. */
final class Problem extends RuntimeException {
    Problem(String message) {
        super(message);
    }
}

package ro.saga.transfer.choreography;

final class FailureReasons {

    private FailureReasons() {
    }

    static String of(RuntimeException error) {
        return error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
    }
}

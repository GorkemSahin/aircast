package local.aircast;

/** UxPlay's answers to the two steps of /fp-setup. */
final class FairPlay {
    static { System.loadLibrary("aircast"); }
    /** Null if the request is of a kind that is not known. */
    static native synchronized byte[] answer(byte[] request);
}

package dev.hookline.common.messages;

/** A message has a format version this code does not understand. Such records go to {@code hookline.poison}. */
public class UnsupportedMessageVersionException extends IllegalArgumentException {

    public UnsupportedMessageVersionException(int version) {
        super("Unsupported message version " + version + "; this build understands " + Messages.VERSION);
    }
}

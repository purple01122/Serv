package dev.actorkit;

/** Something that records the blocks while a take is recorded. */
abstract class BlockRecorder {

    /** Call every game tick while recording. */
    abstract void poll(int tick);

    /** The recorded blocks; call once at the end. */
    abstract WorldData finish();

    abstract int events();
}

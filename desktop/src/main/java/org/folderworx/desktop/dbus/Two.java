package org.folderworx.desktop.dbus;

import org.freedesktop.dbus.Tuple;
import org.freedesktop.dbus.annotations.Position;

/** For calls with two answers. */
public final class Two<A, B> extends Tuple {
    @Position(0) public final A one;
    @Position(1) public final B two;

    public Two(A one, B two) {
        this.one = one;
        this.two = two;
    }
}

package org.folderworx.desktop.dbus;

import java.util.List;
import org.freedesktop.dbus.DBusPath;
import org.freedesktop.dbus.Struct;
import org.freedesktop.dbus.annotations.Position;

/** A secret on its way to or from the desktop's password store. */
public final class Secret extends Struct {
    @Position(0) public final DBusPath session;
    @Position(1) public final List<Byte> parameters;
    @Position(2) public final List<Byte> value;
    @Position(3) public final String type;

    public Secret(DBusPath session, List<Byte> parameters, List<Byte> value, String type) {
        this.session = session;
        this.parameters = parameters;
        this.value = value;
        this.type = type;
    }
}

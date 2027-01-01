package org.folderworx.desktop.dbus;

import java.util.List;
import java.util.Map;
import org.freedesktop.dbus.DBusPath;
import org.freedesktop.dbus.FileDescriptor;
import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.types.Variant;

@DBusInterfaceName("org.freedesktop.NetworkManager")
public interface NetworkManager extends DBusInterface {
    List<DBusPath> GetDevices();
    DBusPath ActivateConnection(DBusPath connection, DBusPath device, DBusPath specific);
    void DeactivateConnection(DBusPath active);
}

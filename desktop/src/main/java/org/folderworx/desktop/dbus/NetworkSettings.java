package org.folderworx.desktop.dbus;

import java.util.List;
import java.util.Map;
import org.freedesktop.dbus.DBusPath;
import org.freedesktop.dbus.FileDescriptor;
import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.types.Variant;

@DBusInterfaceName("org.freedesktop.NetworkManager.Settings")
public interface NetworkSettings extends DBusInterface {
    java.util.List<DBusPath> ListConnections();
    DBusPath AddConnectionUnsaved(Map<String, Map<String, Variant<?>>> connection);
}

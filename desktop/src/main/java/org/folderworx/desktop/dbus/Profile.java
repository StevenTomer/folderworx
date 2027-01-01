package org.folderworx.desktop.dbus;

import java.util.List;
import java.util.Map;
import org.freedesktop.dbus.DBusPath;
import org.freedesktop.dbus.FileDescriptor;
import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.types.Variant;

@DBusInterfaceName("org.bluez.Profile1")
public interface Profile extends DBusInterface {
    void Release();
    void NewConnection(DBusPath device, FileDescriptor fd, Map<String, Variant<?>> properties);
    void RequestDisconnection(DBusPath device);
}

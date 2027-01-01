package org.folderworx.desktop.dbus;

import java.util.List;
import java.util.Map;
import org.freedesktop.dbus.DBusPath;
import org.freedesktop.dbus.FileDescriptor;
import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.types.Variant;

@DBusInterfaceName("org.bluez.Device1")
public interface BluezDevice extends DBusInterface {
    void ConnectProfile(String uuid);
    void Disconnect();
}

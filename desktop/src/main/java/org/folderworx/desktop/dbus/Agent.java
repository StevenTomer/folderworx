package org.folderworx.desktop.dbus;

import org.freedesktop.dbus.DBusPath;
import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.types.UInt16;
import org.freedesktop.dbus.types.UInt32;

@DBusInterfaceName("org.bluez.Agent1")
public interface Agent extends DBusInterface {
    void Release();
    String RequestPinCode(DBusPath device);
    void DisplayPinCode(DBusPath device, String code);
    UInt32 RequestPasskey(DBusPath device);
    void DisplayPasskey(DBusPath device, UInt32 key, UInt16 entered);
    void RequestConfirmation(DBusPath device, UInt32 key);
    void RequestAuthorization(DBusPath device);
    void AuthorizeService(DBusPath device, String uuid);
    void Cancel();
}

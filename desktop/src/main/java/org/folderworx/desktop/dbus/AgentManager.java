package org.folderworx.desktop.dbus;

import org.freedesktop.dbus.DBusPath;
import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.interfaces.DBusInterface;

@DBusInterfaceName("org.bluez.AgentManager1")
public interface AgentManager extends DBusInterface {
    void RegisterAgent(DBusPath agent, String capability);
    void RequestDefaultAgent(DBusPath agent);
    void UnregisterAgent(DBusPath agent);
}

package org.folderworx.desktop.dbus;

import java.util.List;
import java.util.Map;
import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.types.UInt32;
import org.freedesktop.dbus.types.Variant;

@DBusInterfaceName("org.freedesktop.Notifications")
public interface Notifications extends DBusInterface {
    UInt32 Notify(String program, UInt32 replaces, String icon, String title, String text, List<String> actions, Map<String, Variant<?>> hints, int milliseconds);
}

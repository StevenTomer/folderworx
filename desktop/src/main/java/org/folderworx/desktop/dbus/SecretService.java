package org.folderworx.desktop.dbus;

import java.util.List;
import java.util.Map;
import org.freedesktop.dbus.DBusPath;
import org.freedesktop.dbus.annotations.DBusInterfaceName;
import org.freedesktop.dbus.interfaces.DBusInterface;
import org.freedesktop.dbus.types.Variant;

/** The desktop's password store: GNOME Keyring, KWallet, KeePassXC and others. */
@DBusInterfaceName("org.freedesktop.Secret.Service")
public interface SecretService extends DBusInterface {
    Two<Variant<?>, DBusPath> OpenSession(String algorithm, Variant<?> input);
    Two<DBusPath, DBusPath> CreateCollection(Map<String, Variant<?>> properties, String alias);
    Two<List<DBusPath>, List<DBusPath>> SearchItems(Map<String, String> attributes);
    Two<List<DBusPath>, DBusPath> Unlock(List<DBusPath> objects);
    DBusPath ReadAlias(String name);
}

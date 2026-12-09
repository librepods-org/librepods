#ifndef BATTERYPROVIDER_HPP
#define BATTERYPROVIDER_HPP

// Publishes the AirPods battery level to BlueZ through its BatteryProvider API
// (org.bluez.BatteryProviderManager1), so it shows up as org.bluez.Battery1 on
// the device. Bluetooth menus (blueman, GNOME, KDE), UPower and desktop power
// applets then display it like any other Bluetooth battery.

#include <QObject>
#include <QDBusConnection>
#include <QDBusVirtualObject>
#include <QDBusMessage>
#include <QDBusObjectPath>
#include <QDBusVariant>
#include <QDBusArgument>
#include <QDBusMetaType>
#include <QDBusPendingCallWatcher>

#include "deviceinfo.hpp"
#include "battery.hpp"
#include "logger.h"

typedef QMap<QString, QVariantMap> BpInterfaceMap;
typedef QMap<QDBusObjectPath, BpInterfaceMap> BpManagedObjects;

class BatteryProvider : public QDBusVirtualObject
{
    Q_OBJECT

public:
    explicit BatteryProvider(DeviceInfo *deviceInfo, QObject *parent = nullptr)
        : QDBusVirtualObject(parent), m_deviceInfo(deviceInfo), m_bus(QDBusConnection::systemBus())
    {
        qDBusRegisterMetaType<BpInterfaceMap>();
        qDBusRegisterMetaType<BpManagedObjects>();

        if (!m_bus.registerVirtualObject(rootPath(), this, QDBusConnection::SubPath)) {
            LOG_WARN("BatteryProvider: could not export D-Bus object: " << m_bus.lastError().message());
            return;
        }
        m_exported = true;

        connect(m_deviceInfo, &DeviceInfo::batteryStatusChanged, this, &BatteryProvider::update);
        connect(m_deviceInfo, &DeviceInfo::bluetoothAddressChanged, this, &BatteryProvider::update);
    }

    ~BatteryProvider() override
    {
        if (m_registered)
            unregisterProvider();
        if (m_exported)
            m_bus.unregisterObject(rootPath(), QDBusConnection::UnregisterTree);
    }

    QString introspect(const QString &path) const override
    {
        if (path == rootPath()) {
            return QStringLiteral(
                "<interface name=\"org.freedesktop.DBus.ObjectManager\">"
                "<method name=\"GetManagedObjects\"><arg type=\"a{oa{sa{sv}}}\" direction=\"out\"/></method>"
                "<signal name=\"InterfacesAdded\"><arg type=\"o\"/><arg type=\"a{sa{sv}}\"/></signal>"
                "<signal name=\"InterfacesRemoved\"><arg type=\"o\"/><arg type=\"as\"/></signal>"
                "</interface>");
        }
        if (m_registered && path == batteryPath()) {
            return QStringLiteral(
                "<interface name=\"org.bluez.BatteryProvider1\">"
                "<property name=\"Device\" type=\"o\" access=\"read\"/>"
                "<property name=\"Percentage\" type=\"y\" access=\"read\"/>"
                "<property name=\"Source\" type=\"s\" access=\"read\"/>"
                "</interface>");
        }
        return QString();
    }

    bool handleMessage(const QDBusMessage &message, const QDBusConnection &connection) override
    {
        const QString path = message.path();
        const QString iface = message.interface();
        const QString member = message.member();

        if (path == rootPath() && iface == "org.freedesktop.DBus.ObjectManager" && member == "GetManagedObjects") {
            connection.send(message.createReply(QVariant::fromValue(managedObjects())));
            return true;
        }

        if (m_registered && path == batteryPath() && iface == "org.freedesktop.DBus.Properties") {
            const QVariantMap props = batteryProperties();
            const QList<QVariant> args = message.arguments();
            if (member == "GetAll") {
                connection.send(message.createReply(QVariant::fromValue(props)));
                return true;
            }
            if (member == "Get" && args.size() == 2 && props.contains(args.at(1).toString())) {
                connection.send(message.createReply(
                    QVariant::fromValue(QDBusVariant(props.value(args.at(1).toString())))));
                return true;
            }
            connection.send(message.createErrorReply(QDBusError::InvalidArgs, "Unknown property"));
            return true;
        }

        return false;
    }

private slots:
    void update()
    {
        if (!m_exported)
            return;

        const QString address = m_deviceInfo->bluetoothAddress();
        const int percentage = currentPercentage();

        if (address.isEmpty() || percentage < 0) {
            if (m_registered)
                unregisterProvider();
            return;
        }

        if (m_registered && address.compare(m_address, Qt::CaseInsensitive) != 0)
            unregisterProvider();

        if (!m_registered) {
            const QString devicePath = findDevicePath(address);
            if (devicePath.isEmpty()) {
                LOG_WARN("BatteryProvider: no BlueZ device found for " << address);
                return;
            }
            m_address = address;
            m_devicePath = devicePath;
            m_percentage = percentage;
            registerProvider();
            return;
        }

        if (percentage != m_percentage) {
            m_percentage = percentage;
            QDBusMessage signal = QDBusMessage::createSignal(
                batteryPath(), "org.freedesktop.DBus.Properties", "PropertiesChanged");
            signal << QString("org.bluez.BatteryProvider1")
                   << QVariantMap{{"Percentage", QVariant::fromValue<uchar>(static_cast<uchar>(percentage))}}
                   << QStringList();
            m_bus.send(signal);
        }
    }

private:
    static QString rootPath() { return QStringLiteral("/me/kavishdevar/librepods/battery"); }
    static QString batteryPath() { return rootPath() + QStringLiteral("/airpods"); }

    // One number per device: the headset level for AirPods Max, otherwise the
    // lower of the two buds (the one that will run out first). -1 if unknown.
    int currentPercentage() const
    {
        const Battery *battery = m_deviceInfo->getBattery();
        auto clamp = [](int v) { return qBound(0, v, 100); };

        if (battery->isHeadsetAvailable())
            return clamp(battery->getHeadsetLevel());

        const int left = battery->isLeftPodAvailable() ? clamp(battery->getLeftPodLevel()) : -1;
        const int right = battery->isRightPodAvailable() ? clamp(battery->getRightPodLevel()) : -1;
        if (left >= 0 && right >= 0)
            return qMin(left, right);
        return qMax(left, right);
    }

    QVariantMap batteryProperties() const
    {
        return {
            {"Device", QVariant::fromValue(QDBusObjectPath(m_devicePath))},
            {"Percentage", QVariant::fromValue<uchar>(static_cast<uchar>(m_percentage))},
            {"Source", QStringLiteral("LibrePods")},
        };
    }

    BpManagedObjects managedObjects() const
    {
        BpManagedObjects objects;
        if (m_registered || m_registering)
            objects.insert(QDBusObjectPath(batteryPath()), {{"org.bluez.BatteryProvider1", batteryProperties()}});
        return objects;
    }

    QString findDevicePath(const QString &address) const
    {
        QDBusMessage call = QDBusMessage::createMethodCall(
            "org.bluez", "/", "org.freedesktop.DBus.ObjectManager", "GetManagedObjects");
        const QDBusMessage reply = m_bus.call(call);
        if (reply.type() != QDBusMessage::ReplyMessage || reply.arguments().isEmpty())
            return QString();

        BpManagedObjects objects;
        reply.arguments().first().value<QDBusArgument>() >> objects;
        for (auto it = objects.cbegin(); it != objects.cend(); ++it) {
            const QVariantMap device = it.value().value("org.bluez.Device1");
            if (device.value("Address").toString().compare(address, Qt::CaseInsensitive) == 0)
                return it.key().path();
        }
        return QString();
    }

    QString adapterPath() const
    {
        // /org/bluez/hci0/dev_XX_... -> /org/bluez/hci0
        return m_devicePath.section('/', 0, -2);
    }

    void registerProvider()
    {
        // BlueZ calls GetManagedObjects on us before replying, so this must be async.
        m_registering = true;
        QDBusMessage call = QDBusMessage::createMethodCall(
            "org.bluez", adapterPath(), "org.bluez.BatteryProviderManager1", "RegisterBatteryProvider");
        call << QVariant::fromValue(QDBusObjectPath(rootPath()));

        auto *watcher = new QDBusPendingCallWatcher(m_bus.asyncCall(call), this);
        connect(watcher, &QDBusPendingCallWatcher::finished, this, [this](QDBusPendingCallWatcher *w) {
            m_registering = false;
            if (w->isError()) {
                LOG_WARN("BatteryProvider: RegisterBatteryProvider failed: " << w->error().message());
            } else {
                m_registered = true;
                LOG_INFO("BatteryProvider: exported battery level " << m_percentage << "% to BlueZ");
                // The level may have changed while registration was in flight.
                update();
            }
            w->deleteLater();
        });
    }

    void unregisterProvider()
    {
        QDBusMessage call = QDBusMessage::createMethodCall(
            "org.bluez", adapterPath(), "org.bluez.BatteryProviderManager1", "UnregisterBatteryProvider");
        call << QVariant::fromValue(QDBusObjectPath(rootPath()));
        m_bus.asyncCall(call);
        m_registered = false;
        m_address.clear();
        m_devicePath.clear();
        m_percentage = -1;
    }

    DeviceInfo *m_deviceInfo;
    QDBusConnection m_bus;
    bool m_exported = false;
    bool m_registering = false;
    bool m_registered = false;
    QString m_address;
    QString m_devicePath;
    int m_percentage = -1;
};

#endif // BATTERYPROVIDER_HPP

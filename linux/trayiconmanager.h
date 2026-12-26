#include <QObject>
#include <QSystemTrayIcon>

#include "enums.h"

class QMenu;
class QAction;
class QActionGroup;

class TrayIconManager : public QObject
{
    Q_OBJECT
    Q_PROPERTY(bool notificationsEnabled READ notificationsEnabled WRITE setNotificationsEnabled NOTIFY notificationsEnabledChanged)
    Q_PROPERTY(bool trayUsesThemeColor READ trayUsesThemeColor WRITE setTrayUsesThemeColor NOTIFY trayUsesThemeColorChanged)

public:
    explicit TrayIconManager(QObject *parent = nullptr);

    void updateBatteryStatus(const QString &status);

    void updateNoiseControlState(AirpodsTrayApp::Enums::NoiseControlMode);

    void updateConversationalAwareness(bool enabled);

    void showNotification(const QString &title, const QString &message);

    bool notificationsEnabled() const { return m_notificationsEnabled; }
    void setNotificationsEnabled(bool enabled)
    {
        if (m_notificationsEnabled != enabled)
        {
            m_notificationsEnabled = enabled;
            emit notificationsEnabledChanged(enabled);
        }
    }

    bool trayUsesThemeColor() const { return m_trayUsesThemeColor; }
    void setTrayUsesThemeColor(bool enabled)
    {
        if (m_trayUsesThemeColor != enabled)
        {
            m_trayUsesThemeColor = enabled;
            redrawBatteryIcon();
            emit trayUsesThemeColorChanged(enabled);
        }
    }

    void resetTrayIcon()
    {
        m_batteryStatus.clear();
        trayIcon->setIcon(QIcon(":/icons/assets/airpods.png"));
        trayIcon->setToolTip("");
    }

protected:
    bool eventFilter(QObject *watched, QEvent *event) override;

signals:
    void notificationsEnabledChanged(bool enabled);
    void trayUsesThemeColorChanged(bool enabled);

private slots:
    void onTrayIconActivated(QSystemTrayIcon::ActivationReason reason);

private:
    QSystemTrayIcon *trayIcon;
    QMenu *trayMenu;
    QAction *caToggleAction;
    QActionGroup *noiseControlGroup;
    bool m_notificationsEnabled = true;
    bool m_trayUsesThemeColor = false;
    QString m_batteryStatus;

    void setupMenuActions();

    void updateIconFromBattery(const QString &status);
    void redrawBatteryIcon();

signals:
    void trayClicked();
    void noiseControlChanged(AirpodsTrayApp::Enums::NoiseControlMode);
    void conversationalAwarenessToggled(bool enabled);
    void openApp();
    void openSettings();
};
#include <QtTest>
#include "media/mediacontroller.h"
#include "media/pulseaudiocontroller.h"

Q_LOGGING_CATEGORY(librepods, "librepods")

class MockPulseAudioController : public PulseAudioController {
public:
  explicit MockPulseAudioController(QObject *parent = nullptr) : PulseAudioController(parent) {}

  bool initialize() override { return true; }

  QString getDefaultSink() override { return m_defaultSink; }

  int getSinkVolume(const QString &sinkName) override {
    Q_UNUSED(sinkName);
    return m_sinkVolume;
  }

  bool setSinkVolume(const QString &sinkName, int volumePercent) override {
    Q_UNUSED(sinkName);
    m_volumeSetCalls.append(volumePercent);
    m_sinkVolume = volumePercent;
    return true;
  }

  void setDefaultSink(const QString &sink) { m_defaultSink = sink; }

  void setSinkVolumeValue(int volumePercent) { m_sinkVolume = volumePercent; }

  const QList<int> &volumeSetCalls() const { return m_volumeSetCalls; }

  void clearVolumeSetCalls() { m_volumeSetCalls.clear(); }

private:
  QString m_defaultSink;
  int m_sinkVolume = 50;
  QList<int> m_volumeSetCalls;
};

static QByteArray conversationalAwarenessPacket(uint8_t level) {
  static const char header[] = {0x04, 0x00, 0x04, 0x00, 0x4B, 0x00, 0x02, 0x00, 0x01};
  QByteArray packet(header, sizeof(header));
  packet.append(static_cast<char>(level));
  return packet;
}

class ConversationalAwarenessTest : public QObject {
  Q_OBJECT

private slots:
  void speakingLevelsLowerWithoutRestoringOnLevel02();
  void restoreLevels();
  void unknownLevelIsIgnored();
};

void ConversationalAwarenessTest::speakingLevelsLowerWithoutRestoringOnLevel02() {
  MockPulseAudioController pulseAudio;
  pulseAudio.setDefaultSink("bluez_output.AA_BB_CC_DD_EE_FF");
  pulseAudio.setSinkVolumeValue(50);

  MediaController controller(&pulseAudio);
  controller.setConnectedDeviceMacAddress("AA_BB_CC_DD_EE_FF");

  controller.handleConversationalAwareness(conversationalAwarenessPacket(0x01));
  QCOMPARE(pulseAudio.volumeSetCalls(), QList<int>({10}));

  controller.handleConversationalAwareness(conversationalAwarenessPacket(0x02));
  QCOMPARE(pulseAudio.volumeSetCalls(), QList<int>({10, 10}));
}

void ConversationalAwarenessTest::restoreLevels() {
  MockPulseAudioController pulseAudio;
  pulseAudio.setDefaultSink("bluez_output.AA_BB_CC_DD_EE_FF");
  pulseAudio.setSinkVolumeValue(80);

  MediaController controller(&pulseAudio);
  controller.setConnectedDeviceMacAddress("AA_BB_CC_DD_EE_FF");

  controller.handleConversationalAwareness(conversationalAwarenessPacket(0x01));
  pulseAudio.clearVolumeSetCalls();

  for (uint8_t level : {uint8_t(0x03), uint8_t(0x08), uint8_t(0x09)}) {
    pulseAudio.setSinkVolumeValue(80);
    pulseAudio.clearVolumeSetCalls();

    controller.handleConversationalAwareness(conversationalAwarenessPacket(0x01));
    pulseAudio.clearVolumeSetCalls();

    controller.handleConversationalAwareness(conversationalAwarenessPacket(level));
    QCOMPARE(pulseAudio.volumeSetCalls(), QList<int>({80}));
  }
}

void ConversationalAwarenessTest::unknownLevelIsIgnored() {
  MockPulseAudioController pulseAudio;
  pulseAudio.setDefaultSink("bluez_output.AA_BB_CC_DD_EE_FF");
  pulseAudio.setSinkVolumeValue(42);

  MediaController controller(&pulseAudio);
  controller.setConnectedDeviceMacAddress("AA_BB_CC_DD_EE_FF");

  controller.handleConversationalAwareness(conversationalAwarenessPacket(0x01));
  pulseAudio.clearVolumeSetCalls();

  controller.handleConversationalAwareness(conversationalAwarenessPacket(0x7F));
  QVERIFY(pulseAudio.volumeSetCalls().isEmpty());
}

QTEST_MAIN(ConversationalAwarenessTest)
#include "tst_conversational_awareness.moc"
/*
 *
 *  Copyright [ 2020 - 2024 ] Matthew Buckton
 *  Copyright [ 2024 - 2026 ] MapsMessaging B.V.
 *
 *  Licensed under the Apache License, Version 2.0 with the Commons Clause
 *  (the "License"); you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at:
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *      https://commonsclause.com/
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License
 */

package io.mapsmessaging.devices.serial.devices.sensors.sen0547;

import io.mapsmessaging.devices.Device;
import io.mapsmessaging.devices.DeviceType;
import io.mapsmessaging.devices.deviceinterfaces.Sensor;
import io.mapsmessaging.devices.queue.HardwareQueue;
import io.mapsmessaging.devices.queue.HardwareRingBuffer;
import io.mapsmessaging.devices.sensorreadings.SensorReading;
import io.mapsmessaging.devices.serial.devices.sensors.SerialDevice;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

public class Stl19pSensor implements Device, Sensor, HardwareQueue<Stl19pSensor.Scan> {

  static final int FRAME_LENGTH = 47;
  static final int POINTS_PER_FRAME = 12;
  static final int FRAME_HEADER = 0x54;
  static final int FRAME_VER_LEN = 0x2C;
  static final int MAX_QUEUED_SCANS = 20;
  private static final int DETAILED_REVOLUTIONS = 7;
  private final SerialDevice serialPort;
  private final byte[] frameBuffer = new byte[FRAME_LENGTH];
  private final byte[] readBuffer = new byte[1024];
  private final List<Point> currentScan = new ArrayList<>(3500);
  private final HardwareRingBuffer<Scan> scanQueue = new HardwareRingBuffer<>(MAX_QUEUED_SCANS);
  private final HardwareRingBuffer<Scan> detailedQueue = new HardwareRingBuffer<>(MAX_QUEUED_SCANS);
  private final HardwareRingBuffer<Stl19pScanDiffer.ScanChange> changeQueue = new HardwareRingBuffer<>(64);
  private final Stl19pScanDiffer differ = new Stl19pScanDiffer(Stl19pScanDiffer.DEFAULT_THRESHOLD_MM);
  private final List<SensorReading<?>> readings;
  private final Thread readerThread;
  // Reference baseline advances only after a meaningful change; slow changes accumulate.
  private Scan referenceScan;
  private int completedRevolutions;

  private int frameIndex;
  private boolean scanStarted;
  private double previousAngleDegrees = Double.NaN;
  private String currentScanTimestamp;
  private volatile boolean running;
  private volatile IOException readerException;

  public Stl19pSensor(SerialDevice serialPort) throws IOException {
    this.serialPort = Objects.requireNonNull(serialPort, "serialPort");
    open();
    readings = List.of(new Stl19pScanReading(this::readScan));
    running = true;
    readerThread = new Thread(this::readLoop, "stl19p-" + serialPort.getSystemPortName());
    readerThread.setDaemon(true);
    readerThread.start();
  }

  static int crc8(byte[] data, int length) {
    int crc = 0;
    for (int index = 0; index < length; index++) {
      crc ^= data[index] & 0xFF;
      for (int bit = 0; bit < 8; bit++) {
        if ((crc & 0x80) != 0) {
          crc = ((crc << 1) ^ 0x4D) & 0xFF;
        } else {
          crc = (crc << 1) & 0xFF;
        }
      }
    }
    return crc;
  }

  private static int unsignedShortLittleEndian(byte[] data, int offset) {
    return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
  }

  @Override
  public String getName() {
    return "SEN0547";
  }

  @Override
  public String getDescription() {
    return "DFRobot SEN0547 STL-19P 360 degree LiDAR";
  }

  @Override
  public DeviceType getType() {
    return DeviceType.SENSOR;
  }

  @Override
  public List<SensorReading<?>> getReadings() {
    return readings;
  }

  public void open() throws IOException {
    if (serialPort.isOpen()) {
      return;
    }
    if (!serialPort.openPort()) {
      throw new IOException("Failed to open serial port: " + serialPort.getSystemPortName());
    }
  }

  public void close() {
    running = false;
    if (serialPort.isOpen()) {
      serialPort.closePort();
    }
    readerThread.interrupt();
  }

  /**
   * Compatibility accessor; returns immediately, including null when empty.
   */
  public Scan readScan() {
    return getData();
  }

  @Override
  public Scan getData() {
    return scanQueue.getData();
  }

  @Override
  public int queueDepth() {
    return scanQueue.queueDepth();
  }

  @Override
  public boolean hasData() {
    return scanQueue.hasData();
  }

  @Override
  public boolean hasOverrun() {
    return scanQueue.hasOverrun();
  }

  /**
   * Independent FIFO for meaningful scan changes.
   */
  public HardwareQueue<Stl19pScanDiffer.ScanChange> changes() {
    return changeQueue;
  }

  public int getChangeThresholdMm() {
    return differ.getThresholdMm();
  }

  public void setChangeThresholdMm(int thresholdMm) {
    differ.setThresholdMm(thresholdMm);
  }

  public IOException getReaderException() {
    return readerException;
  }

  private void setReaderException(IOException exception) {
    readerException = exception;
  }

  int getQueuedScanCount() {
    return scanQueue.queueDepth();
  }

  /**
   * Independent FIFO of detailed seven-revolution records.
   */
  public HardwareQueue<Scan> detailed() {
    return detailedQueue;
  }

  private void readLoop() {
    while (running) {
      int count;
      try {
        count = serialPort.readBytes(readBuffer, readBuffer.length);
      } catch (RuntimeException e) {
        setReaderException(new IOException("Error reading STL-19P serial port", e));
        return;
      }

      if (!running) {
        return;
      }
      if (count < 0) {
        setReaderException(new IOException("Error reading from serial port, readBytes=" + count));
        return;
      }
      if (count == 0) {
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        continue;
      }

      processBytes(readBuffer, count);
    }
  }

  private void processBytes(byte[] data, int length) {
    for (int index = 0; index < length; index++) {
      processByte(data[index] & 0xFF);
    }
  }

  private void processByte(int value) {
    if (frameIndex == 0) {
      if (value == FRAME_HEADER) {
        frameBuffer[frameIndex++] = (byte) value;
      }
      return;
    }

    if (frameIndex == 1) {
      switch (value) {
        case FRAME_VER_LEN -> frameBuffer[frameIndex++] = (byte) value;
        case FRAME_HEADER -> {
          frameBuffer[0] = (byte) value;
          frameIndex = 1;
        }
        default -> frameIndex = 0;
      }
      return;
    }

    frameBuffer[frameIndex++] = (byte) value;
    if (frameIndex == FRAME_LENGTH) {
      if (crc8(frameBuffer, FRAME_LENGTH - 1) == (frameBuffer[FRAME_LENGTH - 1] & 0xFF)) {
        parseFrame();
      }
      frameIndex = 0;
    }
  }

  private void parseFrame() {
    double startAngleDegrees = unsignedShortLittleEndian(frameBuffer, 4) / 100.0;
    double endAngleDegrees = unsignedShortLittleEndian(frameBuffer, 42) / 100.0;
    double angleSpanDegrees = (endAngleDegrees + 360.0 - startAngleDegrees) % 360.0;
    double angleStepDegrees = angleSpanDegrees / (POINTS_PER_FRAME - 1);

    List<Point> framePoints = new ArrayList<>(POINTS_PER_FRAME);
    for (int pointIndex = 0; pointIndex < POINTS_PER_FRAME; pointIndex++) {
      int offset = 6 + (pointIndex * 3);
      int distanceMm = unsignedShortLittleEndian(frameBuffer, offset);
      int intensity = frameBuffer[offset + 2] & 0xFF;
      double angleDegrees = startAngleDegrees + (pointIndex * angleStepDegrees);
      if (angleDegrees >= 360.0) {
        angleDegrees -= 360.0;
      }
      Point point = new Point(angleDegrees, distanceMm, intensity);
      framePoints.add(point);
      processPoint(point);
    }
    scanQueue.offer(new Scan(Instant.now().toString(), framePoints));
  }

  private synchronized void processPoint(Point point) {
    boolean wrapped = !Double.isNaN(previousAngleDegrees) && point.angleDegrees < 20.0 && previousAngleDegrees > 340.0;
    if (wrapped) {
      if (scanStarted && !currentScan.isEmpty() && ++completedRevolutions == DETAILED_REVOLUTIONS) {
        List<Point> points = new ArrayList<>(currentScan.size());
        for (Point sample : currentScan) {
          double angle = Math.round(sample.angleDegrees * 100.0) / 100.0;
          if (angle >= 360.0)
            angle -= 360.0;
          points.add(new Point(angle, sample.distanceMm, sample.intensity));
        }
        points.sort(Comparator.comparingDouble(Point::getAngleDegrees));
        publishDetailedScan(new Scan(currentScanTimestamp, points));
        currentScan.clear();
        completedRevolutions = 0;
      }
      scanStarted = true;
      if (currentScan.isEmpty())
        currentScanTimestamp = Instant.now().toString();
    }

    if (scanStarted) {
      currentScan.add(point);
    }
    previousAngleDegrees = point.angleDegrees;
  }

  private void publishDetailedScan(Scan scan) {
    detailedQueue.offer(scan);
    Scan previous = referenceScan;
    if (previous == null) {
      referenceScan = scan;
      return;
    }
    Stl19pScanDiffer.ScanChange change = differ.compare(previous, scan);
    if (change.hasChanges()) {
      changeQueue.offer(change);
      referenceScan = scan;
    }
  }

  public static final class Scan {
    private final String timestamp;
    private final List<Point> points;

    private Scan(String timestamp, List<Point> points) {
      this.timestamp = timestamp;
      this.points = List.copyOf(points);
    }

    public String getTimestamp() {
      return timestamp;
    }

    public List<Point> getPoints() {
      return points;
    }
  }

  public static final class Point {
    private final double angleDegrees;
    private final int distanceMm;
    private final int intensity;

    private Point(double angleDegrees, int distanceMm, int intensity) {
      this.angleDegrees = angleDegrees;
      this.distanceMm = distanceMm;
      this.intensity = intensity;
    }

    public double getAngleDegrees() {
      return angleDegrees;
    }

    public int getDistanceMm() {
      return distanceMm;
    }

    public int getIntensity() {
      return intensity;
    }
  }
}

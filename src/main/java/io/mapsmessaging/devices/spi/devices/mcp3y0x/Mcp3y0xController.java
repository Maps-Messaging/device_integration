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

package io.mapsmessaging.devices.spi.devices.mcp3y0x;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.pi4j.context.Context;
import com.pi4j.io.spi.Spi;
import io.mapsmessaging.devices.DeviceType;
import io.mapsmessaging.devices.sensorreadings.SensorReading;
import io.mapsmessaging.devices.spi.SpiDeviceController;
import io.mapsmessaging.schemas.config.SchemaConfig;
import io.mapsmessaging.schemas.config.impl.JsonSchemaConfig;
import lombok.Getter;
import lombok.Setter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Getter
@Setter
public class Mcp3y0xController extends SpiDeviceController {
  private static final String SCHEMA_CURRENT = "current";
  private static final String SCHEMA_INTEGER = "integer";

  private static final String RESOLUTION = "resolution";
  private static final String CHANNELS = "channels";
  private static final String NUMBER = "number";
  private static final String DESCRIPTION = "description";
  private static final String NAME = "Mcp3y0x";

  private final Mcp3y0xDevice device;
  private boolean raiseExceptionOnError = false;

  public Mcp3y0xController() {
    device = null;
  }

  public Mcp3y0xController(Mcp3y0xDevice device) {
    this.device = device;
  }

  @Override
  public SpiDeviceController mount(Context pi4j, Map<String, String> map) {
    int spiBus = Integer.parseInt(map.get("spiBus"));
    int chipSelectInt = Integer.parseInt(map.get("spiChipSelect"));
    int spiModeInt = Integer.parseInt(map.get("spiMode"));

    int resolution = Integer.parseInt(map.get(RESOLUTION));
    int channels = Integer.parseInt(map.get(CHANNELS));

    String description = "Microchip Technology Analog to Digital " + channels + " channel " + resolution + " bit convertor";
    Spi spi = createDevice(pi4j, getName(), description, spiBus, getChipSelect(chipSelectInt), getMode(spiModeInt));
    return new Mcp3y0xController(new Mcp3y0xDevice(spi, resolution, channels));
  }

  public DeviceType getType() {
    return device.getType();
  }

  @Override
  public String getName() {
    if (device == null)
      return NAME;
    return device.getName();
  }

  @Override
  public String getDescription() {
    if (device == null)
      return NAME;
    return device.getDescription();
  }

  public List<SensorReading<?>> getSensors() {
    return device != null ? device.getReadings() : new ArrayList<>();
  }

  public byte[] getDeviceConfiguration() {
    JsonObject jsonObject = new JsonObject();
    if (device != null) {
      jsonObject.addProperty(RESOLUTION, device.getBits());
      jsonObject.addProperty(CHANNELS, device.getChannels());
      jsonObject.addProperty("dutyCycle", Mcp3y0xDevice.getDutyCycle());
    }
    return gson.toJson(jsonObject).getBytes(StandardCharsets.UTF_8);
  }

  public byte[] getDeviceState() {
    JsonObject jsonObject = new JsonObject();
    JsonArray jsonArray = new JsonArray();
    if (device != null) {
      for (short x = 0; x < device.channels; x++) {
        jsonArray.add(device.readFromChannel(false, x));
      }
    }
    jsonObject.add(SCHEMA_CURRENT, jsonArray);
    return gson.toJson(jsonObject).getBytes(StandardCharsets.UTF_8);
  }

  @Override
  public byte[] updateDeviceConfiguration(byte[] val) throws IOException {
    return new byte[0];
  }

  public SchemaConfig getSchema() {
    JsonSchemaConfig config = new JsonSchemaConfig(buildSchema());
    config.setComments("SPI device Analog to Digital convertor");
    config.setTitle(getName());
    config.setVersion(1);
    config.setResourceType("sensor");
    config.setUniqueId(getSchemaId());
    config.setDescription("Returns JSON object containing the latest readings from all channels");
    return config;
  }

  private String buildSchema() {
    JsonObject schema = new JsonObject();
    schema.addProperty("type", "object");

    JsonObject values = new JsonObject();
    values.addProperty("type", "array");
    values.addProperty(DESCRIPTION, "Current ADC conversion codes in ascending channel order");
    JsonObject sample = new JsonObject();
    sample.addProperty("type", SCHEMA_INTEGER);
    sample.addProperty("minimum", 0);
    sample.addProperty("maximum", device == null ? 4095 : (1 << device.getBits()) - 1);
    values.add("items", sample);
    int channelCount = device == null ? 0 : device.getChannels();
    values.addProperty("minItems", channelCount);
    values.addProperty("maxItems", channelCount);

    JsonObject stateProperties = new JsonObject();
    stateProperties.add(SCHEMA_CURRENT, values);
    schema.add("properties", stateProperties);
    JsonArray required = new JsonArray();
    required.add(SCHEMA_CURRENT);
    schema.add("required", required);
    schema.addProperty("additionalProperties", false);

    // getDeviceConfiguration() returns this separate object.
    JsonObject configuration = new JsonObject();
    configuration.addProperty("type", "object");
    JsonObject configurationProperties = new JsonObject();
    JsonObject resolution = new JsonObject();
    resolution.addProperty("type", SCHEMA_INTEGER);
    resolution.addProperty(DESCRIPTION, "ADC resolution in bits");
    JsonArray supportedResolutions = new JsonArray();
    supportedResolutions.add(10);
    supportedResolutions.add(12);
    resolution.add("enum", supportedResolutions);
    configurationProperties.add(RESOLUTION, resolution);
    JsonObject channels = new JsonObject();
    channels.addProperty("type", SCHEMA_INTEGER);
    channels.addProperty(DESCRIPTION, "Number of ADC channels");
    JsonArray supportedChannelCounts = new JsonArray();
    supportedChannelCounts.add(4);
    supportedChannelCounts.add(8);
    channels.add("enum", supportedChannelCounts);
    configurationProperties.add(CHANNELS, channels);
    JsonObject dutyCycle = new JsonObject();
    dutyCycle.addProperty("type", SCHEMA_INTEGER);
    dutyCycle.addProperty(DESCRIPTION, "Legacy dutyCycle metadata value, not a measured conversion rate");
    configurationProperties.add("dutyCycle", dutyCycle);
    configuration.add("properties", configurationProperties);
    schema.add("x-deviceConfiguration", configuration);
    return gson.toJson(schema);
  }
}

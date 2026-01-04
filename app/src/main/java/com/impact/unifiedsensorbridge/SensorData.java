package com.impact.unifiedsensorbridge;

/**
 * SensorData - Data structure for unified sensor information
 * Used to pass sensor data between Unity and Android bridge
 */
public class SensorData {
    // Polar Verity Sense data
    public int heartRate = 0;
    public int heartRateVariability = 0;
    public int rrInterval = 0;
    public boolean polarConnected = false;
    
    // Shimmer3 GSR+ data
    public int gsrRaw = 0;
    public double gsrResistance = 0.0;
    public double gsrConductance = 0.0;
    public int ppgRaw = 0;
    public int accelX = 0, accelY = 0, accelZ = 0;
    public int gyroX = 0, gyroY = 0, gyroZ = 0;
    public boolean shimmerConnected = false;
    
    // Common data
    public long timestamp = System.currentTimeMillis();
    
    public SensorData() {
        // Default constructor
    }
    
    public SensorData(int heartRate, int gsrRaw, double gsrResistance, 
                     int accelX, int accelY, int accelZ, 
                     boolean polarConnected, boolean shimmerConnected) {
        this.heartRate = heartRate;
        this.gsrRaw = gsrRaw;
        this.gsrResistance = gsrResistance;
        this.accelX = accelX;
        this.accelY = accelY;
        this.accelZ = accelZ;
        this.polarConnected = polarConnected;
        this.shimmerConnected = shimmerConnected;
        this.timestamp = System.currentTimeMillis();
    }
    
    /**
     * Convert sensor data to JSON format for Unity
     */
    public String toJson() {
        StringBuilder json = new StringBuilder();
        json.append("{");
        json.append("\"timestamp\":").append(timestamp).append(",");
        json.append("\"heartRate\":").append(heartRate).append(",");
        json.append("\"rrInterval\":").append(rrInterval).append(",");
        json.append("\"polarConnected\":").append(polarConnected).append(",");
        json.append("\"gsrRaw\":").append(gsrRaw).append(",");
        json.append("\"gsrResistance\":").append(gsrResistance).append(",");
        json.append("\"gsrConductance\":").append(gsrConductance).append(",");
        json.append("\"ppgRaw\":").append(ppgRaw).append(",");
        json.append("\"accelX\":").append(accelX).append(",");
        json.append("\"accelY\":").append(accelY).append(",");
        json.append("\"accelZ\":").append(accelZ).append(",");
        json.append("\"shimmerConnected\":").append(shimmerConnected);
        json.append("}");
        return json.toString();
    }
    
    @Override
    public String toString() {
        return "SensorData{" +
                "HR=" + heartRate +
                ", GSR=" + gsrRaw +
                ", AccelZ=" + accelZ +
                ", PolarConn=" + polarConnected +
                ", ShimmerConn=" + shimmerConnected +
                ", timestamp=" + timestamp +
                '}';
    }
}
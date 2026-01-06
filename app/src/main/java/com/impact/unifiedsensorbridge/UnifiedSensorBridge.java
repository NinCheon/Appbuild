package com.impact.unifiedsensorbridge;

/**
 * UnifiedSensorBridge - Polar과 Shimmer3 통합 브리지 (Real Data 버전)
 */
public class UnifiedSensorBridge {

    // 기본 생성자 - Unity에서 AndroidJavaObject로 인스턴스화하기 위해 필요
    public UnifiedSensorBridge() {
        System.out.println("[UNIFIED_DEBUG] Default constructor called");
    }

    private PolarBridge polarBridge;        // SDK Mode 지원 BLE
    private Shimmer3Bridge shimmerBridge;

    private android.content.Context androidContext;
    
    private final SensorData latestData = new SensorData();
    private boolean isRecording = false;

    // JSON/caching: avoid rebuilding strings and spamming logs on every poll.
    private volatile boolean verboseLogging = false;
    private long seq = 0;
    private int lastSignature = 0;
    private String cachedJson = "{}";
    private long cachedSeq = -1;
    
    public static class SensorData {
        // Polar 센서 데이터
        public int heartRate = 0;
        public int heartRateVariability = 0;
        public int rrInterval = 0;
        public int ppInterval = 0;
        public int ppg0 = 0;
        public int ppg1 = 0;
        public int ppg2 = 0;
        public int ppg3 = 0;
        public boolean polarConnected = false;
        
        // Shimmer3 센서 데이터
        public int gsrRaw = 0;
        public double gsrResistance = 0.0;
        public double gsrConductance = 0.0;
        public boolean gsrResistanceAvailable = false;
        public boolean gsrConductanceAvailable = false;
        public int ppgRaw = 0;
        // Explicit ADC fields (for verification/UI)
        public int intAdc = 0;
        public int extAdc = 0;
        public int adc0 = 0, adc1 = 0, adc2 = 0, adc3 = 0, adc4 = 0, adc5 = 0;
        public int shimmerFrameLen = 0;
        public int shimmerFrameStatus = 0;
        public int accelX = 0, accelY = 0, accelZ = 0;
        public int gyroX = 0, gyroY = 0, gyroZ = 0;
        public boolean shimmerConnected = false;

        // Pure/raw visibility (so Unity can log without heuristic parsing)
        public String polarHrSource = "NONE";
        public int polarRawLen = 0;
        public String polarRawBase64 = "";
        public long shimmerPacketCounter = 0;
        public int shimmerRawLen = 0;
        public String shimmerRawBase64 = "";
        
        public long timestamp = System.currentTimeMillis();
    }
    
    public void initialize() {
        initialize(null); // 기존 호환성을 위한 오버로드
    }
    
    public void initialize(Object context) {
        System.out.println("UNIFIED: Initializing UnifiedSensorBridge with REAL sensor connections");
        
        // Validate context
        if (context == null) {
            System.out.println("UNIFIED: WARNING - No context provided, some features may not work");
        } else {
            System.out.println("UNIFIED: Context received: " + context.getClass().getSimpleName());
        }

        if (context instanceof android.content.Context) {
            androidContext = (android.content.Context) context;
        } else {
            androidContext = null;
        }
        
        try {
            // Polar Bridge 초기화 (REAL SDK Mode)
            polarBridge = new PolarBridge();
            polarBridge.initialize(context);
            System.out.println("UNIFIED: Polar bridge initialized successfully");
            
            // Shimmer3 Bridge 초기화 (REAL Hardware Mode)
            shimmerBridge = new Shimmer3Bridge();
            shimmerBridge.initialize(context);
            System.out.println("UNIFIED: Shimmer bridge initialized successfully");
            
        } catch (Exception e) {
            System.out.println("UNIFIED: ERROR during bridge initialization: " + e.getMessage());
            e.printStackTrace();
        }
        
        System.out.println("UNIFIED: Both sensor bridges initialized");
        System.out.println("UNIFIED: Target devices - Polar: 24:AC:AC:0A:B0:92, Shimmer: FD:55:7A:AB:FE:75");
        System.out.println("UNIFIED: Ready for manual sensor connections via connectAllSensors()");
    }
    
    public void connectToPolar() {
        if (polarBridge != null) {
            polarBridge.connect("24:AC:AC:0A:B0:92");
            System.out.println("UNIFIED: Connecting to REAL Polar sensor");
        }
    }
    
    public void connectToShimmer() {
        if (shimmerBridge != null) {
            System.out.println("UNIFIED: Initiating Shimmer3 connection...");
            boolean connected = shimmerBridge.connect("FD:55:7A:AB:FE:75");
            if (connected) {
                System.out.println("UNIFIED: Shimmer3 connected successfully");
                System.out.println("UNIFIED: Shimmer status - " + shimmerBridge.getConnectionStatus());
            } else {
                System.out.println("UNIFIED: Shimmer3 connection failed, forcing connection...");
                shimmerBridge.forceConnect();
            }
        } else {
            System.out.println("UNIFIED: ERROR - Shimmer bridge not initialized!");
        }
    }
    
    public void connectAllSensors() {
        System.out.println("UNIFIED: ==> connectAllSensors() called from Unity");
        
        try {
            // Connect Polar first
            System.out.println("UNIFIED: Connecting to Polar sensor...");
            connectToPolar();
            
            // Brief pause between connections
            Thread.sleep(500);
            
            // Connect Shimmer
            System.out.println("UNIFIED: Connecting to Shimmer sensor...");
            connectToShimmer();
            
            // Wait for connections to stabilize
            Thread.sleep(1000);
            
            // Verify and report final status
            System.out.println("UNIFIED: ==> Connection attempt completed");
            String finalStatus = getConnectionStatusReport();
            System.out.println("UNIFIED: Final Status:\n" + finalStatus);
            
        } catch (InterruptedException e) {
            System.out.println("UNIFIED: Connection process interrupted");
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            System.out.println("UNIFIED: ERROR in connectAllSensors: " + e.getMessage());
            e.printStackTrace();
        }
    }
    
    // Add Unity-friendly individual connection methods
    public boolean connectPolarSensor() {
        System.out.println("UNIFIED: Unity requested Polar connection");
        connectToPolar();
        return polarBridge != null && polarBridge.isConnected();
    }
    
    public boolean connectShimmerSensor() {
        System.out.println("UNIFIED: Unity requested Shimmer connection");
        connectToShimmer();
        return shimmerBridge != null && shimmerBridge.isConnected();
    }
    
    public void updateData() {
        // Polar 데이터 업데이트
        PolarBridge.PolarData polarData = null;
        if (polarBridge != null) {
            polarData = polarBridge.getLatestData();
            latestData.heartRate = polarData.heartRate;
            latestData.heartRateVariability = polarData.heartRateVariability;
            latestData.rrInterval = polarData.rrInterval;
            latestData.ppg0 = polarData.ppg0;
            latestData.ppg1 = polarData.ppg1;
            latestData.ppg2 = polarData.ppg2;
            latestData.ppg3 = polarData.ppg3;
            latestData.ppInterval = polarData.ppInterval;
            latestData.polarConnected = polarData.isConnected;

            latestData.polarHrSource = polarBridge.getHrSource();
            latestData.polarRawLen = polarBridge.getLastRawLen();
            latestData.polarRawBase64 = polarBridge.getLastRawBase64();
        }
        
        // Shimmer3 데이터 업데이트
        Shimmer3Bridge.Shimmer3Data shimmerData = null;
        if (shimmerBridge != null) {
            shimmerData = shimmerBridge.getLatestData();
            latestData.gsrRaw = shimmerData.gsrRaw;
            latestData.gsrResistance = shimmerData.gsrResistance;
            latestData.gsrConductance = shimmerData.gsrConductance;
            latestData.gsrResistanceAvailable = shimmerData.gsrResistanceAvailable;
            latestData.gsrConductanceAvailable = shimmerData.gsrConductanceAvailable;
            latestData.ppgRaw = shimmerData.ppgRaw;
            latestData.intAdc = shimmerData.intAdc;
            latestData.extAdc = shimmerData.extAdc;
            latestData.adc0 = shimmerData.adc0;
            latestData.adc1 = shimmerData.adc1;
            latestData.adc2 = shimmerData.adc2;
            latestData.adc3 = shimmerData.adc3;
            latestData.adc4 = shimmerData.adc4;
            latestData.adc5 = shimmerData.adc5;
            latestData.shimmerFrameLen = shimmerData.frameLen;
            latestData.shimmerFrameStatus = shimmerData.frameStatus;
            latestData.accelX = shimmerData.accelX;
            latestData.accelY = shimmerData.accelY;
            latestData.accelZ = shimmerData.accelZ;
            latestData.gyroX = shimmerData.gyroX;
            latestData.gyroY = shimmerData.gyroY;
            latestData.gyroZ = shimmerData.gyroZ;
            latestData.shimmerConnected = shimmerData.isConnected;

            latestData.shimmerPacketCounter = shimmerBridge.getPacketCounter();
            latestData.shimmerRawLen = shimmerBridge.getLastRawLen();
            latestData.shimmerRawBase64 = shimmerBridge.getLastRawBase64();
        } else {
            // Set default values if shimmer bridge is null
            latestData.gsrRaw = 0;
            latestData.gsrResistance = 0.0;
            latestData.gsrConductance = 0.0;
            latestData.gsrResistanceAvailable = false;
            latestData.gsrConductanceAvailable = false;
            latestData.ppgRaw = 0;
            latestData.intAdc = 0;
            latestData.extAdc = 0;
            latestData.adc0 = latestData.adc1 = latestData.adc2 = latestData.adc3 = latestData.adc4 = latestData.adc5 = 0;
            latestData.shimmerFrameLen = 0;
            latestData.shimmerFrameStatus = 0;
            latestData.accelX = latestData.accelY = latestData.accelZ = 0;
            latestData.gyroX = latestData.gyroY = latestData.gyroZ = 0;
            latestData.shimmerConnected = false;

            latestData.shimmerPacketCounter = 0;
            latestData.shimmerRawLen = 0;
            latestData.shimmerRawBase64 = "";
        }

        if (polarBridge == null) {
            latestData.polarHrSource = "NONE";
            latestData.polarRawLen = 0;
            latestData.polarRawBase64 = "";
        }

        // Determine whether anything actually changed.
        int sig = 17;
        sig = 31 * sig + latestData.heartRate;
        sig = 31 * sig + latestData.heartRateVariability;
        sig = 31 * sig + latestData.rrInterval;
        sig = 31 * sig + latestData.ppInterval;
        sig = 31 * sig + (latestData.polarConnected ? 1 : 0);
        sig = 31 * sig + latestData.gsrRaw;
        long gsrResBits = Double.doubleToLongBits(latestData.gsrResistance);
        sig = 31 * sig + (int) (gsrResBits ^ (gsrResBits >>> 32));
        long gsrConBits = Double.doubleToLongBits(latestData.gsrConductance);
        sig = 31 * sig + (int) (gsrConBits ^ (gsrConBits >>> 32));
        sig = 31 * sig + latestData.ppgRaw;
        sig = 31 * sig + latestData.accelX;
        sig = 31 * sig + latestData.accelY;
        sig = 31 * sig + latestData.accelZ;
        sig = 31 * sig + latestData.gyroX;
        sig = 31 * sig + latestData.gyroY;
        sig = 31 * sig + latestData.gyroZ;
        sig = 31 * sig + (latestData.shimmerConnected ? 1 : 0);

        // IMPORTANT: In pure/raw mode numeric fields may remain 0.
        // Include raw payload/counters so seq/timestamp advance as notifications arrive.
        sig = 31 * sig + latestData.polarRawLen;
        sig = 31 * sig + (latestData.polarHrSource != null ? latestData.polarHrSource.hashCode() : 0);
        sig = 31 * sig + (latestData.polarRawBase64 != null ? latestData.polarRawBase64.hashCode() : 0);
        sig = 31 * sig + latestData.shimmerRawLen;
        sig = 31 * sig + (int) (latestData.shimmerPacketCounter ^ (latestData.shimmerPacketCounter >>> 32));
        sig = 31 * sig + (latestData.shimmerRawBase64 != null ? latestData.shimmerRawBase64.hashCode() : 0);

        if (sig != lastSignature) {
            lastSignature = sig;
            seq++;

            long polarTs = (polarData != null) ? polarData.timestamp : 0L;
            long shimmerTs = (shimmerData != null) ? shimmerData.timestamp : 0L;
            long candidate = Math.max(polarTs, shimmerTs);
            long now = System.currentTimeMillis();
            latestData.timestamp = Math.max(candidate, now);
        }
    }
    
    public String getDataAsJSON() {
        if (verboseLogging) {
            System.out.println("UNIFIED: Unity requested JSON data");
        }
        
        try {
            updateData();

            // If nothing changed since last call, reuse cached JSON string.
            if (cachedSeq == seq && cachedJson != null) {
                return cachedJson;
            }
            
            StringBuilder json = new StringBuilder();
            json.append("{");
            json.append("\"seq\":").append(seq).append(",");
            // 기존 키들 유지
            json.append("\"heartRate\":").append(latestData.heartRate).append(",");
            json.append("\"heartRateVariability\":").append(latestData.heartRateVariability).append(","); // hrv → heartRateVariability 변경
            json.append("\"rrInterval\":").append(latestData.rrInterval).append(",");
            json.append("\"ppInterval\":").append(latestData.ppInterval).append(",");
            json.append("\"ppg0\":").append(latestData.ppg0).append(",");
            json.append("\"ppg1\":").append(latestData.ppg1).append(",");
            json.append("\"ppg2\":").append(latestData.ppg2).append(",");
            json.append("\"ppg3\":").append(latestData.ppg3).append(",");
            json.append("\"polarConnected\":").append(latestData.polarConnected).append(",");
            json.append("\"gsrRaw\":").append(latestData.gsrRaw).append(",");
            json.append("\"gsrResistance\":").append(latestData.gsrResistance).append(",");
            json.append("\"gsrConductance\":").append(latestData.gsrConductance).append(",");
            json.append("\"gsrResistanceAvailable\":").append(latestData.gsrResistanceAvailable).append(",");
            json.append("\"gsrConductanceAvailable\":").append(latestData.gsrConductanceAvailable).append(",");

            // Not implemented/decoded yet, keep placeholders but mark as unavailable.
            json.append("\"gsrBiasVoltage\":0.0,");
            json.append("\"gsrBiasVoltageAvailable\":false,");
            json.append("\"gsrBiasCurrent\":0.0,");
            json.append("\"gsrBiasCurrentAvailable\":false,");
            json.append("\"ppgRaw\":").append(latestData.ppgRaw).append(",");
            json.append("\"intAdc\":").append(latestData.intAdc).append(",");
            json.append("\"extAdc\":").append(latestData.extAdc).append(",");
            json.append("\"adc0\":").append(latestData.adc0).append(",");
            json.append("\"adc1\":").append(latestData.adc1).append(",");
            json.append("\"adc2\":").append(latestData.adc2).append(",");
            json.append("\"adc3\":").append(latestData.adc3).append(",");
            json.append("\"adc4\":").append(latestData.adc4).append(",");
            json.append("\"adc5\":").append(latestData.adc5).append(",");
            json.append("\"frameLen\":").append(latestData.shimmerFrameLen).append(",");
            json.append("\"frameStatus\":").append(latestData.shimmerFrameStatus).append(",");
            json.append("\"ppgAC\":0.0,");
            json.append("\"ppgACAvailable\":false,");
            json.append("\"pressure\":0.0,");
            json.append("\"pressureAvailable\":false,");
            json.append("\"temperature\":0.0,");
            json.append("\"temperatureAvailable\":false,");
            json.append("\"accelX\":").append(latestData.accelX).append(",");
            json.append("\"accelY\":").append(latestData.accelY).append(",");
            json.append("\"accelZ\":").append(latestData.accelZ).append(",");
            json.append("\"gyroX\":").append(latestData.gyroX).append(",");
            json.append("\"gyroY\":").append(latestData.gyroY).append(",");
            json.append("\"gyroZ\":").append(latestData.gyroZ).append(",");
            json.append("\"shimmerConnected\":").append(latestData.shimmerConnected).append(",");
            json.append("\"polarHrSource\":\"").append(latestData.polarHrSource).append("\",");
            json.append("\"polarRawLen\":").append(latestData.polarRawLen).append(",");
            json.append("\"polarRawBase64\":\"").append(latestData.polarRawBase64).append("\",");
            json.append("\"shimmerPacketCounter\":").append(latestData.shimmerPacketCounter).append(",");
            json.append("\"shimmerRawLen\":").append(latestData.shimmerRawLen).append(",");
            json.append("\"shimmerRawBase64\":\"").append(latestData.shimmerRawBase64).append("\",");
            json.append("\"timestamp\":").append(latestData.timestamp);
            json.append("}");
            
            cachedJson = json.toString();
            cachedSeq = seq;

            if (verboseLogging) {
                System.out.println("UNIFIED: Returning JSON: " + cachedJson);
            }
            return cachedJson;
            
        } catch (Exception e) {
            System.out.println("UNIFIED: ERROR generating JSON: " + e.getMessage());
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    public void setVerboseLogging(boolean enabled) {
        verboseLogging = enabled;
    }
    
    public SensorData getLatestData() {
        updateData();
        return latestData;
    }
    
    public void startRecording() {
        isRecording = true;
        if (androidContext != null) {
            String path = RawCsvLogger.getInstance().start(androidContext, "unified");
            System.out.println("UNIFIED: Raw CSV logging started: " + path);
        }
        System.out.println("UNIFIED: Recording started");
    }
    
    public void stopRecording() {
        isRecording = false;
        String path = RawCsvLogger.getInstance().stop();
        if (path != null) {
            System.out.println("UNIFIED: Raw CSV logging stopped: " + path);
        }
        System.out.println("UNIFIED: Recording stopped");
    }

    public String startRawCsvLogging(String sessionTag) {
        if (androidContext == null) return null;
        return RawCsvLogger.getInstance().start(androidContext, sessionTag);
    }

    public String stopRawCsvLogging() {
        return RawCsvLogger.getInstance().stop();
    }

    public String getRawCsvPath() {
        return RawCsvLogger.getInstance().getCurrentPath();
    }

    public boolean isRawCsvLogging() {
        return RawCsvLogger.getInstance().isRunning();
    }

    public long getRawCsvLineCount() {
        return RawCsvLogger.getInstance().getLineCount();
    }

    public String getRawCsvLastError() {
        return RawCsvLogger.getInstance().getLastError();
    }
    
    public boolean isRecording() {
        return isRecording;
    }
    
    public String getConnectionStatusReport() {
        StringBuilder report = new StringBuilder();
        report.append("=== Sensor Connection Status ===").append("\n");
        
        if (polarBridge != null) {
            report.append("Polar: ").append(polarBridge.getConnectionStatus()).append("\n");
        } else {
            report.append("Polar: Bridge not initialized").append("\n");
        }
        
        if (shimmerBridge != null) {
            report.append("Shimmer: ").append(shimmerBridge.getConnectionStatus()).append("\n");
        } else {
            report.append("Shimmer: Bridge not initialized").append("\n");
        }
        
        report.append("Recording: ").append(isRecording ? "Active" : "Stopped");
        return report.toString();
    }
    
    public void disconnect() {
        if (polarBridge != null) {
            polarBridge.disconnect();
        }
        if (shimmerBridge != null) {
            shimmerBridge.disconnect();
        }
        System.out.println("UNIFIED: All sensors disconnected");
    }
    
    // 추가된 public 메서드들
    public void connectToDevices(String shimmerMac, String polarMac) {
        System.out.println("UNIFIED: Connecting to devices - Shimmer: " + shimmerMac + ", Polar: " + polarMac);
        
        if (shimmerBridge != null) {
            shimmerBridge.connect(shimmerMac);
        }
        
        if (polarBridge != null) {
            polarBridge.connect(polarMac);
        }
    }
    
    public boolean isConnected() {
        boolean polarConnected = (polarBridge != null && polarBridge.isConnected());
        boolean shimmerConnected = (shimmerBridge != null && shimmerBridge.isConnected());
        return polarConnected || shimmerConnected;
    }
    
    public void startShimmerStream() {
        System.out.println("UNIFIED: Starting Shimmer stream");
        if (shimmerBridge != null) {
            // Shimmer 스트리밍 시작 로직
        }
    }
    
    public void startPolarStream() {
        System.out.println("UNIFIED: Starting Polar stream");  
        if (polarBridge != null) {
            // Polar 스트리밍 시작 로직
        }
    }
    
    public void stopAllStreams() {
        System.out.println("UNIFIED: Stopping all streams");
        if (shimmerBridge != null) {
            shimmerBridge.stopStreaming();
        }
        if (polarBridge != null) {
            // Polar 스트리밍 중지 로직
        }
    }
    
    public void shutdown() {
        System.out.println("UNIFIED: Shutting down all bridges");
        if (polarBridge != null) {
            polarBridge.shutdown();
        }
        if (shimmerBridge != null) {
            shimmerBridge.shutdown();
        }
    }
}
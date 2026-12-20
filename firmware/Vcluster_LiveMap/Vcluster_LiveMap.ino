#include <TFT_eSPI.h>
#include <SPI.h>
#include <math.h>
#include <BLEDevice.h>
#include <BLEServer.h>
#include <BLEUtils.h>
#include <BLE2902.h>
#include <freertos/FreeRTOS.h>
#include <freertos/portmacro.h>

TFT_eSPI tft = TFT_eSPI();

// ================= PIN CONFIGURATION =================

#define BATTERY_PIN 34
#define FUEL_PIN    35

// ================= COLOUR CONFIGURATION ==============

#define BG_COLOR     0x0862
#define PANEL_COLOR  0x1105
#define BORDER_COLOR 0x32AD
#define MUTED_COLOR  0xADB8
#define CYAN_COLOR   0x3DFF
#define GREEN_COLOR  0x4EF0
#define RED_COLOR    0xEA28
#define YELLOW_COLOR 0xFE62
#define TRACK_COLOR  0x324A

#define INK_COLOR 0xFFFF
#define ACTIVE_COLOR 0x122B

// ================= SYSTEM VARIABLES ==================

float batteryVoltage = 0.0;
int fuelLevel = 0;

float previousBattery = -1.0;
int previousFuel = -1;

int vehicleSpeed = 0;

bool bluetoothConnected = false;

int previousWarning = -1;

unsigned long lastUpdate = 0;

const unsigned long updateInterval = 300;

// ================= BLE GATT ==========================
#define SERVICE_UUID "12345678-1234-1234-1234-123456789abc"
#define BATTERY_UUID "12345678-1234-1234-1234-123456789ab1"
#define FUEL_UUID    "12345678-1234-1234-1234-123456789ab2"
#define NAV_UUID     "12345678-1234-1234-1234-123456789ab3"
#define SPEED_UUID   "12345678-1234-1234-1234-123456789ab4"
BLEServer* server = nullptr;
BLECharacteristic *batteryChar, *fuelChar;
portMUX_TYPE stateMux = portMUX_INITIALIZER_UNLOCKED;
bool connected = false, restartAdvertising = false;
unsigned long incomingSpeedAt = 0;
int incomingSpeed = 0, incomingDirection = 0, incomingDistance = 0;
int navDirection = 0, navDistance = 0;
unsigned long lastNotify = 0;

// Map protocol: viewport 300 x 150, north-up.
#define ROADS_UUID "12345678-1234-1234-1234-123456789ab5"
#define ROUTE_UUID "12345678-1234-1234-1234-123456789ab6"
#define POSITION_UUID "12345678-1234-1234-1234-123456789ab7"
#define CONTROL_UUID "12345678-1234-1234-1234-123456789ab8"
BLECharacteristic* mapControl = nullptr;
struct Segment { int16_t x1,y1,x2,y2; };
struct MapFrame {
  Segment roads[60], route[40];
  int nr,np,id,x,y,heading;
  bool valid,position;
};
MapFrame activeMap={}, stagingMap={};
bool receivingMap=false, mapDirty=false;
unsigned long frameStarted=0;
void clearMapsLocked() {
  activeMap={}; stagingMap={}; receivingMap=false; mapDirty=true;
}
// Strict decimal CSV parser; no trailing fields or signed coordinates.
bool mapFields(const std::string& v, const char* prefix, int* a, int count) {
  size_t p=strlen(prefix);
  if(v.compare(0,p,prefix)!=0) return false;
  for(int i=0;i<count;i++) {
    if(p>=v.size() || v[p++]!=',') return false;
    int n=0, digits=0;
    while(p<v.size() && v[p]>='0' && v[p]<='9') {
      if(++digits>9) return false;
      n=n*10+v[p++]-'0';
    }
    if(!digits) return false;
    a[i]=n;
  }
  return p==v.size();
}
class MapCallbacks : public BLECharacteristicCallbacks {
  int kind;
public:
  MapCallbacks(int k):kind(k){}
  void onWrite(BLECharacteristic* c) override {
    std::string v=c->getValue(); int a[5]={};
    bool begin=kind==3 && mapFields(v,"BEGIN",a,1);
    bool end=kind==3 && mapFields(v,"END",a,1);
    bool clear=kind==3 && v=="CLEAR";
    bool seg=kind<2 && mapFields(v,kind==0?"R":"P",a,5);
    bool pos=kind==2 && mapFields(v,"V",a,4);
    unsigned long now=millis();
    portENTER_CRITICAL(&stateMux);
    if(connected) {
      if(receivingMap && now-frameStarted>30000) receivingMap=false;
      if(clear) clearMapsLocked();
      else if(begin) { stagingMap={}; stagingMap.id=a[0]; receivingMap=true; frameStarted=now; }
      else if(end && receivingMap && stagingMap.id==a[0]) {
        stagingMap.valid=true; activeMap=stagingMap; receivingMap=false; mapDirty=true;
      } else if(seg && receivingMap && stagingMap.id==a[0] && a[1]<300 && a[2]<150 && a[3]<300 && a[4]<150) {
        Segment q={(int16_t)a[1],(int16_t)a[2],(int16_t)a[3],(int16_t)a[4]};
        if(kind==0 && stagingMap.nr<60) stagingMap.roads[stagingMap.nr++]=q;
        if(kind==1 && stagingMap.np<40) stagingMap.route[stagingMap.np++]=q;
      } else if(pos && a[1]<300 && a[2]<150 && a[3]<=360) {
        MapFrame* f=nullptr;
        if(receivingMap && stagingMap.id==a[0]) f=&stagingMap;
        else if(activeMap.valid && activeMap.id==a[0]) f=&activeMap;
        if(f){f->x=a[1];f->y=a[2];f->heading=a[3]%360;f->position=true;if(f==&activeMap)mapDirty=true;}
      }
    }
    portEXIT_CRITICAL(&stateMux);
  }
};

class ClusterServerCallbacks : public BLEServerCallbacks {
  void onConnect(BLEServer*) override {
    portENTER_CRITICAL(&stateMux);
    connected = true;
    portEXIT_CRITICAL(&stateMux);
    Serial.println("Mobile device connected");
  }
  void onDisconnect(BLEServer*) override {
    portENTER_CRITICAL(&stateMux);
    connected = false;
    restartAdvertising = true;
    incomingSpeed = incomingDirection = incomingDistance = 0;
    incomingSpeedAt = 0;
    clearMapsLocked();
    portEXIT_CRITICAL(&stateMux);
    Serial.println("Mobile device disconnected");
  }
};

bool parseNumber(const std::string& s, int maxValue, int& result) {
  if (s.empty() || s.size() > 6) return false;
  int n = 0;
  for (char c : s) {
    if (c < '0' || c > '9') return false;
    n = n * 10 + c - '0';
    if (n > maxValue) return false;
  }
  result = n;
  return true;
}

class InputCallbacks : public BLECharacteristicCallbacks {
  bool speedInput;
public:
  InputCallbacks(bool speed) : speedInput(speed) {}
  void onWrite(BLECharacteristic* c) override {
    std::string value = c->getValue();
    int n = 0, direction = 0;
    if (speedInput) {
      if (!parseNumber(value, 300, n)) return;
    } else if (value != "CLEAR") {
      size_t comma = value.find(',');
      if (comma == std::string::npos) return;
      std::string turn = value.substr(0, comma);
      if (turn == "STRAIGHT") direction = 1;
      else if (turn == "LEFT") direction = 2;
      else if (turn == "RIGHT") direction = 3;
      else if (turn == "UTURN") direction = 4;
      else return;
      if (!parseNumber(value.substr(comma + 1), 999999, n)) return;
    }
    portENTER_CRITICAL(&stateMux);
    if (connected) {
      if (speedInput) { incomingSpeed = n; incomingSpeedAt = millis(); }
      else { incomingDirection = direction; incomingDistance = n; }
    }
    portEXIT_CRITICAL(&stateMux);
    Serial.printf("Received: %s\n", value.c_str());
  }
};

void publishSensors() {
  char b[16], f[16];
  snprintf(b, sizeof(b), "%.2f", batteryVoltage);
  snprintf(f, sizeof(f), "%d", fuelLevel);
  batteryChar->setValue(b);
  fuelChar->setValue(f);
  if (bluetoothConnected) { batteryChar->notify(); fuelChar->notify(); }
}

void setupBLE() {
  BLEDevice::init("Vcluster");
  BLEDevice::setMTU(185);
  server = BLEDevice::createServer();
  server->setCallbacks(new ClusterServerCallbacks());
  BLEService* service = server->createService(SERVICE_UUID, 40);
  batteryChar = service->createCharacteristic(BATTERY_UUID, BLECharacteristic::PROPERTY_READ | BLECharacteristic::PROPERTY_NOTIFY);
  fuelChar = service->createCharacteristic(FUEL_UUID, BLECharacteristic::PROPERTY_READ | BLECharacteristic::PROPERTY_NOTIFY);
  batteryChar->addDescriptor(new BLE2902());
  fuelChar->addDescriptor(new BLE2902());
  service->createCharacteristic(NAV_UUID, BLECharacteristic::PROPERTY_WRITE)->setCallbacks(new InputCallbacks(false));
  service->createCharacteristic(SPEED_UUID, BLECharacteristic::PROPERTY_WRITE)->setCallbacks(new InputCallbacks(true));
  service->createCharacteristic(ROADS_UUID, BLECharacteristic::PROPERTY_WRITE)->setCallbacks(new MapCallbacks(0));
  service->createCharacteristic(ROUTE_UUID, BLECharacteristic::PROPERTY_WRITE)->setCallbacks(new MapCallbacks(1));
  service->createCharacteristic(POSITION_UUID, BLECharacteristic::PROPERTY_WRITE)->setCallbacks(new MapCallbacks(2));
  mapControl=service->createCharacteristic(CONTROL_UUID, BLECharacteristic::PROPERTY_WRITE | BLECharacteristic::PROPERTY_NOTIFY);
  mapControl->addDescriptor(new BLE2902());
  mapControl->setCallbacks(new MapCallbacks(3));
  publishSensors();
  service->start();
  BLEDevice::getAdvertising()->addServiceUUID(SERVICE_UUID);
  BLEDevice::getAdvertising()->setScanResponse(true);
  BLEDevice::startAdvertising();
  Serial.println("BLE ready: Vcluster");
}

// ================= ADC READING =======================

int readAverageADC(int pin) {

  long total = 0;

  for (int i = 0; i < 20; i++) {
    total += analogRead(pin);
    
  }

  return total / 20;
}

// ================= SENSOR MONITORING =================

void readSensors() {

  int batteryADC = readAverageADC(BATTERY_PIN);
  int fuelADC = readAverageADC(FUEL_PIN);

  // Simulated battery voltage: 10V to 14V
  batteryVoltage = 10.0 +
                   (batteryADC / 4095.0) * 4.0;

  // Fuel percentage: 0 to 100
  fuelLevel = map(fuelADC, 0, 4095, 0, 100);

  fuelLevel = constrain(fuelLevel, 0, 100);
}

// ================= COLOUR LOGIC ======================

uint16_t getBatteryColor() {

  if (batteryVoltage < 11.0)
    return RED_COLOR;

  if (batteryVoltage < 12.0)
    return YELLOW_COLOR;

  return GREEN_COLOR;
}

uint16_t getFuelColor() {

  if (fuelLevel <= 15)
    return RED_COLOR;

  if (fuelLevel <= 30)
    return YELLOW_COLOR;

  return GREEN_COLOR;
}

// ================= TOUCH AND MULTI-PAGE HMI =================
uint16_t calData[5] = {564, 3179, 329, 3211, 7};
const uint16_t TOUCH_THRESHOLD = 100; // Raw pressure threshold
int page = 0;
bool touchHeld = false;
unsigned long releasedAt = 0, lastTrip = 0, tripMs = 0;
float tripKm = 0;
int maxSpeed = 0;
int zoomLevel = 1;

void panel(int x,int y,int w,int h) {
  tft.fillRoundRect(x,y,w,h,6,PANEL_COLOR);
  tft.drawRoundRect(x,y,w,h,6,BORDER_COLOR);
}
void textAt(const char* text,int x,int y,int font,uint16_t color,uint16_t bg=PANEL_COLOR) {
  tft.setTextDatum(MC_DATUM);
  tft.setTextColor(color,bg);
  tft.drawString(text,x,y,font);
}
void drawHeader() {
  tft.fillRect(0,0,320,25,BG_COLOR);
  textAt("Vcluster",70,12,2,CYAN_COLOR,BG_COLOR);
  textAt(bluetoothConnected?"BLE ON":"BLE OFF",280,12,1,bluetoothConnected?GREEN_COLOR:MUTED_COLOR,BG_COLOR);
  tft.drawFastHLine(8,24,304,BORDER_COLOR);
}
void drawTabs() {
  const char* names[]={"Home","Map","Trip","Health"};
  for(int i=0;i<4;i++) {
    int x=4+i*79; uint16_t c=i==page?ACTIVE_COLOR:PANEL_COLOR;
    tft.fillRoundRect(x,205,75,31,5,c);
    tft.drawRoundRect(x,205,75,31,5,BORDER_COLOR);
    textAt(names[i],x+37,220,2,i==page?CYAN_COLOR:INK_COLOR,c);
  }
}
void drawSpeedometer() {
  panel(8,30,148,94);
  int cx=82,cy=81,r=39;
  for(int a=150;a<=390;a+=2) {
    float rad=a*PI/180.0;
    uint16_t c=(a<=150+constrain(vehicleSpeed,0,160)*240/160)?RED_COLOR:TRACK_COLOR;
    tft.drawLine(cx+cos(rad)*r,cy+sin(rad)*r,cx+cos(rad)*(r-4),cy+sin(rad)*(r-4),c);
  }
  char b[12]; snprintf(b,sizeof(b),"%d",vehicleSpeed);
  textAt(b,82,78,4,INK_COLOR);
  textAt("km/h",82,106,2,CYAN_COLOR);
}
const char* turnName() {
  const char* names[]={"Waiting for app","STRAIGHT","LEFT","RIGHT","U-TURN"};
  return names[constrain(navDirection,0,4)];
}
void distanceText(char* b,size_t n) {
  if(navDistance>=1000) snprintf(b,n,"%.1f km",navDistance/1000.0);
  else snprintf(b,n,"%d m",navDistance);
}
void drawNavigation() {
  panel(164,30,148,94);
  textAt("NAVIGATION",238,41,1,MUTED_COLOR);
  if(!navDirection) { textAt("Waiting for app",238,78,2,INK_COLOR); return; }
  int x=238,y=70; uint16_t c=CYAN_COLOR;
  if(navDirection==1) {tft.fillTriangle(x,y-18,x-13,y,x+13,y,c);tft.fillRect(x-5,y,10,17,c);}
  else if(navDirection==2||navDirection==3) {
    int d=navDirection==2?-1:1;
    tft.fillRect(x-5,y-5,10,22,c); tft.fillRect(d<0?x-19:x,y-5,19,10,c);
    tft.fillTriangle(x+d*28,y,x+d*14,y-12,x+d*14,y+12,c);
  } else {tft.drawRoundRect(x-16,y-17,32,28,9,c);tft.fillTriangle(x-22,y+5,x-10,y+5,x-16,y+17,c);}
  char b[24]; distanceText(b,sizeof(b)); textAt(b,238,99,2,INK_COLOR); textAt(turnName(),238,115,1,MUTED_COLOR);
}
void drawSensors() {
  panel(8,130,148,49); panel(164,130,148,49);
  char b[24]; textAt("BATTERY",48,139,1,MUTED_COLOR);
  snprintf(b,sizeof(b),"%.1f V",batteryVoltage); textAt(b,82,159,4,getBatteryColor());
  int charge=constrain((int)round((batteryVoltage-10)*25),0,100);
  tft.drawRect(115,135,24,10,getBatteryColor()); tft.fillRect(139,138,3,4,getBatteryColor());
  if(charge) tft.fillRect(117,137,charge*20/100,6,getBatteryColor());
  textAt("FUEL",187,139,1,MUTED_COLOR);
  snprintf(b,sizeof(b),"%d%%",fuelLevel); textAt(b,260,146,4,getFuelColor());
  tft.fillRoundRect(174,164,128,8,3,TRACK_COLOR);
  int w=fuelLevel*128/100; if(w) tft.fillRect(174,164,w,8,getFuelColor());
}
void drawWarning() {
  bool b=batteryVoltage<11, f=fuelLevel<=15;
  const char* msg=b&&f?"LOW BATTERY + LOW FUEL":b?"LOW BATTERY":f?"LOW FUEL":"SYSTEM NORMAL";
  tft.fillRect(8,183,304,18,BG_COLOR);
  textAt(msg,160,192,1,b||f?RED_COLOR:GREEN_COLOR,BG_COLOR);
}
void wideLine(int x1,int y1,int x2,int y2,int w,uint16_t c,uint16_t bg) {
  for(int i=-w/2;i<=w/2;i++) {if(x1==x2)tft.drawLine(x1+i,y1,x2+i,y2,c);else tft.drawLine(x1,y1+i,x2,y2+i,c);}
}
// Sprite keeps drawing off-screen; approximately 45 KB at 8-bit colour.
TFT_eSprite mapSprite(&tft);
bool spriteReady=false;
void drawMap() {
  MapFrame f;
  portENTER_CRITICAL(&stateMux);
  f=activeMap; mapDirty=false;
  portEXIT_CRITICAL(&stateMux);
  if(!spriteReady) { mapSprite.setColorDepth(8); spriteReady=mapSprite.createSprite(300,150)!=nullptr; }
  if(!spriteReady) { panel(8,28,304,151); textAt("Map memory unavailable",160,100,2,RED_COLOR); return; }
  mapSprite.fillSprite(PANEL_COLOR);
  for(int i=0;i<f.nr;i++) {
    Segment q=f.roads[i];
    for(int d=-1;d<=1;d++) mapSprite.drawLine(q.x1+d,q.y1,q.x2+d,q.y2,0x4AAC);
    for(int d=-1;d<=1;d++) mapSprite.drawLine(q.x1,q.y1+d,q.x2,q.y2+d,0x4AAC);
  }
  for(int i=0;i<f.np;i++) {
    Segment q=f.route[i];
    for(int d=-2;d<=2;d++) {mapSprite.drawLine(q.x1+d,q.y1,q.x2+d,q.y2,CYAN_COLOR);mapSprite.drawLine(q.x1,q.y1+d,q.x2,q.y2+d,CYAN_COLOR);}
  }
  if(f.valid && f.position) {
    float a=f.heading*PI/180.0f;
    int x=f.x,y=f.y;
    mapSprite.fillCircle(x,y,10,TRACK_COLOR);
    mapSprite.fillTriangle(x+sin(a)*10,y-cos(a)*10,x+sin(a+2.5f)*8,y-cos(a+2.5f)*8,x+sin(a-2.5f)*8,y-cos(a-2.5f)*8,INK_COLOR);
  }
  mapSprite.setTextDatum(MC_DATUM);
  mapSprite.setTextColor(INK_COLOR,PANEL_COLOR);
  if(!f.valid) mapSprite.drawString("Waiting for map data",150,75,2);
  else if(!f.nr && !f.np) mapSprite.drawString("No road geometry",150,75,2);
  mapSprite.fillRoundRect(3,3,105,32,4,BG_COLOR);
  mapSprite.setTextColor(INK_COLOR,BG_COLOR);
  char b[48]; distanceText(b,sizeof(b));
  mapSprite.drawString(navDirection?b:"Navigation",55,12,2);
  mapSprite.drawString(turnName(),55,26,1);
  for(int i=0;i<2;i++) {
    mapSprite.fillRoundRect(267,65+i*33,30,29,4,BG_COLOR);
    mapSprite.drawRoundRect(267,65+i*33,30,29,4,BORDER_COLOR);
    mapSprite.drawString(i?"-":"+",282,79+i*33,4);
  }
  mapSprite.fillRect(0,139,300,11,BG_COLOR);
  snprintf(b,sizeof(b),"%d km/h   %.1f V   %d%%",vehicleSpeed,batteryVoltage,fuelLevel);
  mapSprite.drawString(b,150,144,1);
  mapSprite.pushSprite(10,27);
}
void requestMapZoom(const char* cmd) {
  if(bluetoothConnected && mapControl){mapControl->setValue(cmd);mapControl->notify();}
}
void drawTrip() {
  panel(8,30,148,70);panel(164,30,148,70);panel(8,106,148,73);panel(164,106,148,73);
  char b[32];
  textAt("EST. DISTANCE",82,43,1,MUTED_COLOR);snprintf(b,sizeof(b),"%.2f km",tripKm);textAt(b,82,73,4,CYAN_COLOR);
  textAt("AVG SPEED",238,43,1,MUTED_COLOR);snprintf(b,sizeof(b),"%.0f km/h",tripMs?tripKm*3600000.0/tripMs:0);textAt(b,238,73,4,CYAN_COLOR);
  textAt("CONNECTED TIME",82,119,1,MUTED_COLOR);snprintf(b,sizeof(b),"%lu:%02lu",tripMs/60000,(tripMs/1000)%60);textAt(b,82,145,4,INK_COLOR);
  textAt("MAX SPEED",238,119,1,MUTED_COLOR);snprintf(b,sizeof(b),"%d km/h",maxSpeed);textAt(b,238,145,4,INK_COLOR);
  textAt("Tap here to reset trip",82,170,1,MUTED_COLOR);
}
bool speedFresh = false;
void healthRow(int y, const char* label, const char* value, uint16_t color) {
  panel(8,y,304,27);
  tft.setTextDatum(ML_DATUM);
  tft.setTextColor(INK_COLOR,PANEL_COLOR);
  tft.drawString(label,17,y+13,2);
  tft.setTextDatum(MR_DATUM);
  tft.setTextColor(color,PANEL_COLOR);
  tft.drawString(value,303,y+13,2);
}
void drawHealth() {
  char b[32];
  snprintf(b,sizeof(b),"%.1f V",batteryVoltage); healthRow(30,"Battery",b,getBatteryColor());
  snprintf(b,sizeof(b),"%d%%",fuelLevel); healthRow(60,"Fuel",b,getFuelColor());
  healthRow(90,"Bluetooth",bluetoothConnected?"Connected":"Disconnected",bluetoothConnected?GREEN_COLOR:MUTED_COLOR);
  snprintf(b,sizeof(b),"%d km",fuelLevel*6); healthRow(120,"Estimated range",b,CYAN_COLOR);
  // Existing protocol has no GPS validity flag; never infer GPS from simulated speed.
  healthRow(150,"GPS status", "Not reported",MUTED_COLOR);
}
void drawContent() {
  if(page==0){drawSpeedometer();drawNavigation();drawSensors();}
  else if(page==1)drawMap();else if(page==2)drawTrip();else drawHealth();
  drawWarning();
}
void drawDashboard() {tft.fillScreen(BG_COLOR);drawHeader();drawContent();drawTabs();previousBattery=batteryVoltage;previousFuel=fuelLevel;previousWarning=(batteryVoltage<11?1:0)+(fuelLevel<=15?2:0);}
void handleTouch() {
  uint16_t x=0,y=0;
  // Bypass getTouch() multi-sample validation, which can miss short taps.
  bool pressed = tft.getTouchRawZ() >= TOUCH_THRESHOLD;
  if (pressed) {
    uint16_t rawX, rawY;
    tft.getTouchRaw(&rawX, &rawY);
    // TFT_eSPI calibration flags: bit 0 swaps axes; bits 1/2 invert X/Y.
    // Apply the same calibration transform using signed arithmetic.
    int32_t sx = (calData[4] & 1) ? rawY : rawX;
    int32_t sy = (calData[4] & 1) ? rawX : rawY;
    sx = (sx - calData[0]) * 320 / calData[1];
    sy = (sy - calData[2]) * 240 / calData[3];
    if (calData[4] & 2) sx = 320 - sx;
    if (calData[4] & 4) sy = 240 - sy;
    // Allow small edge overshoot, but reject clearly invalid samples.
    if (sx < -12 || sx > 331 || sy < -12 || sy > 251) pressed = false;
    else { x = constrain(sx, 0, 319); y = constrain(sy, 0, 239); }
  }
  unsigned long now=millis();
  if(!pressed) {
    if(touchHeld && now-releasedAt>=20) touchHeld=false;
    return;
  }
  releasedAt=now;
  if(touchHeld) return;
  touchHeld=true;
  // Entire bottom strip is tappable, including gaps between buttons.
  if(y>=201 && y<240 && x<320) {
    int n=x/80;
    if(n!=page){page=n;tft.fillRect(0,25,320,215,BG_COLOR);drawContent();drawTabs();previousBattery=batteryVoltage;previousFuel=fuelLevel;}
  } else if(page==1&&x>=277&&x<310&&y>=92&&y<154){requestMapZoom(y<123?"ZOOM_IN":"ZOOM_OUT");}
  else if(page==2&&x>=8&&x<=156&&y>=158&&y<=179){tripKm=0;tripMs=0;maxSpeed=0;drawTrip();}
}

// ================= STARTUP SCREEN ====================

void showStartupScreen() {

  tft.fillScreen(BG_COLOR);

  tft.setTextDatum(MC_DATUM);

  tft.setTextColor(CYAN_COLOR, BG_COLOR);

  tft.drawString(
    "Vcluster", 160, 90, 4
  );

  tft.setTextColor(INK_COLOR, BG_COLOR);

  tft.drawString(
    "Initializing System", 160, 125, 2
  );

  tft.drawRoundRect(
    60, 150, 200, 12, 4, BORDER_COLOR
  );

  for (int i = 0; i < 196; i += 4) {

    tft.fillRect(
      62, 152, i, 8, CYAN_COLOR
    );

    delay(15);
  }

  delay(300);
}

// ================= SETUP =============================

void setup() {

  Serial.begin(115200);

  pinMode(BATTERY_PIN, INPUT);
  pinMode(FUEL_PIN, INPUT);

  analogReadResolution(12);

  analogSetPinAttenuation(
    BATTERY_PIN, ADC_11db
  );

  analogSetPinAttenuation(
    FUEL_PIN, ADC_11db
  );

  tft.init();

  // Landscape: 320 x 240
  tft.setRotation(1);
  tft.setTouch(calData);

  showStartupScreen();

  readSensors();

  drawDashboard();

  setupBLE();
  Serial.println("Instrument cluster initialized");
}

// ================= MAIN LOOP =========================

void loop() {
  handleTouch();
  bool link, restart;
  int speed, direction, distance;
  unsigned long speedAt;
  portENTER_CRITICAL(&stateMux);
  link=connected; restart=restartAdvertising; restartAdvertising=false;
  speed=incomingSpeed; speedAt=incomingSpeedAt; direction=incomingDirection; distance=incomingDistance;
  portEXIT_CRITICAL(&stateMux);
  if(restart&&!link) server->startAdvertising();
  unsigned long now=millis();
  if(lastTrip && bluetoothConnected && link && speedAt && now-speedAt<=5000) {
    unsigned long dt=now-lastTrip;
    tripMs+=dt; tripKm+=vehicleSpeed*dt/3600000.0f;
    if(vehicleSpeed>maxSpeed)maxSpeed=vehicleSpeed;
  }
  lastTrip=now;
  bool linkChanged=link!=bluetoothConnected;
  speedFresh=link && speedAt && now-speedAt<=5000;
  if(!speedFresh) speed=0;
  bool speedChanged=speed!=vehicleSpeed;
  bool navChanged=direction!=navDirection||distance!=navDistance;
  bluetoothConnected=link;vehicleSpeed=speed;navDirection=direction;navDistance=distance;
  if(linkChanged){drawHeader();if(page==3)drawHealth();}
  if(page==0){if(speedChanged)drawSpeedometer();handleTouch();if(page==0&&(navChanged||linkChanged))drawNavigation();}
  handleTouch();
  bool redrawMap;
  portENTER_CRITICAL(&stateMux);
  redrawMap=mapDirty;
  portEXIT_CRITICAL(&stateMux);
  if(page==1&&(navChanged||speedChanged||linkChanged||redrawMap))drawMap();
  handleTouch();
  if(now-lastUpdate>=updateInterval){
    lastUpdate=now;readSensors();
    handleTouch();
    if(page==0){if(fabs(batteryVoltage-previousBattery)>=0.05||fuelLevel!=previousFuel){drawSensors();previousBattery=batteryVoltage;previousFuel=fuelLevel;}}
    else if(page==1){if(fabs(batteryVoltage-previousBattery)>=0.05||fuelLevel!=previousFuel){drawMap();previousBattery=batteryVoltage;previousFuel=fuelLevel;}}
    else if(page==2){static unsigned long lastTripDraw=0;if(now-lastTripDraw>=1000){lastTripDraw=now;drawTrip();}}
    else if(page==3){if(linkChanged||fabs(batteryVoltage-previousBattery)>=0.05||fuelLevel!=previousFuel){drawHealth();previousBattery=batteryVoltage;previousFuel=fuelLevel;}}
    int warning=(batteryVoltage<11?1:0)+(fuelLevel<=15?2:0);if(warning!=previousWarning){previousWarning=warning;drawWarning();}
  }
  if(now-lastNotify>=1000){lastNotify=now;publishSensors();}
  yield();
}

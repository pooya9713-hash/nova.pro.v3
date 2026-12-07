/*
  NOVA Care PRO - ESP32-S3 N16R8
  Wi-Fi AP: NOVA-CARE / nova12345 / http://192.168.4.1
  Libraries:
    SparkFun MAX3010x Pulse and Proximity Sensor Library
    ArduinoJson 7
  Prototype only. Do not use for clinical decisions or real medication delivery.
*/
#include <WiFi.h>
#include <WebServer.h>
#include <Preferences.h>
#include <Wire.h>
#include <ArduinoJson.h>
#include "MAX30105.h"
#include "heartRate.h"

static const char* AP_SSID = "NOVA-CARE";
static const char* AP_PASS = "nova12345";

static const int PIN_SDA=8, PIN_SCL=9;
static const int PIN_RELAY=10;       // relay driver input, never connect motor to GPIO
static const int PIN_DROP=11;        // active LOW pulse to GND
static const int LED_PINS[3]={12,13,14};
static const bool RELAY_ACTIVE_HIGH=true;
static const bool LED_ACTIVE_HIGH=true;
static const uint32_t IR_CONTACT_THRESHOLD=50000;
static const uint8_t MAX_MEDS=8;

WebServer server(80);
Preferences prefs;
MAX30105 particleSensor;
bool sensorFound=false, wearingSelected=false, motorOn=false, timeValid=false;
bool ledOn[3]={false,false,false};
String ledName[3]={"Room light","Bedside light","Hall light"};
String lastEvent="No event yet";
long irValue=0;
float bpmNow=0;
int bpmDisplay=0;
uint32_t lastBeatMs=0, motorStartedMs=0;
uint32_t epochSync=0, millisSync=0;
int timezoneOffsetMin=0;
int activeMed=-1;
bool dropHandled=false;

struct Medication {
  int id;
  String name;
  int hour, minute, intervalMin, maxRunSec;
  bool enabled;
  uint64_t nextDue;
  uint64_t lastDose;
};
Medication meds[MAX_MEDS];
int medCount=0;

void relayWrite(bool on){
  motorOn=on;
  digitalWrite(PIN_RELAY, (on==RELAY_ACTIVE_HIGH)?HIGH:LOW);
}
uint64_t utcNow(){ return timeValid ? (uint64_t)epochSync+(millis()-millisSync)/1000UL : 0; }
uint64_t localNow(){ uint64_t u=utcNow(); return u ? u+(int64_t)timezoneOffsetMin*60 : 0; }
String stamp(){
  uint64_t e=localNow(); if(!e)return "time-not-synced";
  time_t t=(time_t)e; struct tm tmv; gmtime_r(&t,&tmv);
  char b[24]; strftime(b,sizeof(b),"%Y-%m-%d %H:%M:%S",&tmv); return String(b);
}
void logEvent(const String& s){
  lastEvent=stamp()+" | "+s;
  prefs.putString("lastEvent",lastEvent);
  Serial.println(lastEvent);
}
void saveMeds(){
  JsonDocument d; JsonArray a=d["items"].to<JsonArray>();
  for(int i=0;i<medCount;i++){
    JsonObject o=a.add<JsonObject>(); o["id"]=meds[i].id; o["name"]=meds[i].name;
    o["hour"]=meds[i].hour; o["minute"]=meds[i].minute; o["intervalMin"]=meds[i].intervalMin;
    o["maxRunSec"]=meds[i].maxRunSec; o["enabled"]=meds[i].enabled;
    o["nextDue"]=meds[i].nextDue; o["lastDose"]=meds[i].lastDose;
  }
  String s; serializeJson(d,s); prefs.putString("meds",s);
}
void loadMeds(){
  String s=prefs.getString("meds",""); if(!s.length())return;
  JsonDocument d; if(deserializeJson(d,s))return;
  JsonArray a=d["items"].as<JsonArray>();
  for(JsonObject o:a){
    if(medCount>=MAX_MEDS)break;
    Medication &m=meds[medCount++];
    m.id=o["id"]|medCount; m.name=String((const char*)(o["name"]|"Medicine"));
    m.hour=o["hour"]|8; m.minute=o["minute"]|0; m.intervalMin=o["intervalMin"]|1440;
    m.maxRunSec=o["maxRunSec"]|5; m.enabled=o["enabled"]|true;
    m.nextDue=o["nextDue"]|0ULL; m.lastDose=o["lastDose"]|0ULL;
  }
}
void saveLeds(){
  JsonDocument d; JsonArray a=d.to<JsonArray>();
  for(int i=0;i<3;i++){JsonObject o=a.add<JsonObject>();o["id"]=i;o["name"]=ledName[i];o["on"]=ledOn[i];}
  String s;serializeJson(d,s);prefs.putString("leds",s);
}
void loadLeds(){
  String s=prefs.getString("leds","");if(!s.length())return;
  JsonDocument d;if(deserializeJson(d,s))return;JsonArray a=d.as<JsonArray>();
  for(JsonObject o:a){int i=o["id"]|-1;if(i<0||i>2)continue;ledName[i]=String((const char*)(o["name"]|ledName[i].c_str()));ledOn[i]=o["on"]|false;}
}
void applyLed(int i){digitalWrite(LED_PINS[i],(ledOn[i]==LED_ACTIVE_HIGH)?HIGH:LOW);}
void stopMotor(const String& reason, bool confirmed){
  if(!motorOn)return;
  relayWrite(false);
  if(activeMed>=0 && activeMed<medCount){
    Medication &m=meds[activeMed];
    if(confirmed){
      m.lastDose=localNow();
      if(m.intervalMin>0)m.nextDue=m.lastDose+(uint64_t)m.intervalMin*60;
      else {m.enabled=false;m.nextDue=0;}
      saveMeds();
    } else {
      // Avoid immediate repeated restart after a timeout; operator must inspect/reset schedule.
      m.nextDue=localNow()+300;
      saveMeds();
    }
  }
  logEvent(reason);
  activeMed=-1; dropHandled=false;
}
void startMotor(int idx){
  if(motorOn || idx<0 || idx>=medCount)return;
  activeMed=idx; relayWrite(true); motorStartedMs=millis(); dropHandled=false;
  logEvent("Dispenser mechanism started for: "+meds[idx].name);
}
void updateHeart(){
  if(!sensorFound){bpmNow=0;bpmDisplay=0;return;}
  irValue=particleSensor.getIR();
  bool contact=irValue>(long)IR_CONTACT_THRESHOLD;
  if(!wearingSelected || !contact){bpmNow=0;bpmDisplay=0;return;}
  if(checkForBeat(irValue)){
    uint32_t delta=millis()-lastBeatMs;lastBeatMs=millis();
    float candidate=60.0f/(delta/1000.0f);
    if(candidate>=40 && candidate<=200){
      bpmNow=candidate;
      static float values[5]={0};static uint8_t pos=0;
      values[pos++%5]=candidate;
      float sum=0;int n=0;for(float v:values)if(v>0){sum+=v;n++;}
      bpmDisplay=n?(int)(sum/n+0.5f):0;
    }
  }
}
void checkDropAndTimeout(){
  if(!motorOn)return;
  if(!dropHandled && digitalRead(PIN_DROP)==LOW){
    dropHandled=true;
    stopMotor("Drop sensor pulse received; motor stopped (sensor confirmation only)",true);
    return;
  }
  if(millis()-motorStartedMs >= (uint32_t)meds[activeMed].maxRunSec*1000UL)
    stopMotor("TIMEOUT: no drop pulse; motor stopped; inspect mechanism",false);
}
uint64_t nextDailyTime(int hh,int mm,uint64_t nowLocal){
  time_t t=(time_t)nowLocal;struct tm tmv;gmtime_r(&t,&tmv);
  tmv.tm_hour=hh;tmv.tm_min=mm;tmv.tm_sec=0;
  time_t candidate=mktime(&tmv);
  if((uint64_t)candidate<=nowLocal)candidate+=86400;
  return (uint64_t)candidate;
}
void checkSchedule(){
  if(!timeValid||motorOn)return;
  uint64_t now=localNow();
  for(int i=0;i<medCount;i++){
    Medication &m=meds[i];if(!m.enabled)continue;
    if(m.nextDue==0)m.nextDue=nextDailyTime(m.hour,m.minute,now);
    if(now>=m.nextDue){saveMeds();startMotor(i);return;}
  }
}
void sendStatus(){
  JsonDocument d;
  d["ip"]=WiFi.softAPIP().toString();d["timeValid"]=timeValid;d["epoch"]=(uint32_t)utcNow();
  d["bpm"]=bpmDisplay;d["wearing"]=wearingSelected;d["sensorFound"]=sensorFound;
  d["wearState"]=!wearingSelected?"monitoring-paused":(irValue>(long)IR_CONTACT_THRESHOLD?"contact-detected":"no-contact");
  d["signal"]=!sensorFound?"MAX30102-not-found":(irValue>(long)IR_CONTACT_THRESHOLD?"contact-signal":"weak/no-contact");
  d["ir"]=irValue;d["motorOn"]=motorOn;d["lastEvent"]=lastEvent;
  JsonArray a=d["leds"].to<JsonArray>();
  for(int i=0;i<3;i++){JsonObject o=a.add<JsonObject>();o["id"]=i;o["name"]=ledName[i];o["on"]=ledOn[i];}
  String out;serializeJson(d,out);server.send(200,"application/json",out);
}
void handleWear(){
  JsonDocument d;if(deserializeJson(d,server.arg("plain"))){server.send(400,"application/json","{\"ok\":false}");return;}
  wearingSelected=d["wearing"]|false;logEvent(wearingSelected?"Wrist monitoring selected":"Wrist monitoring paused; sensor removal is not an alarm");
  server.send(200,"application/json","{\"ok\":true}");
}
void handleTime(){
  JsonDocument d;if(deserializeJson(d,server.arg("plain"))){server.send(400,"application/json","{\"ok\":false}");return;}
  uint64_t e=d["epoch"]|0ULL;if(e<1700000000ULL){server.send(400,"application/json","{\"ok\":false,\"error\":\"invalid epoch\"}");return;}
  epochSync=(uint32_t)e;millisSync=millis();timezoneOffsetMin=d["tzOffsetMin"]|0;timeValid=true;
  for(int i=0;i<medCount;i++)if(meds[i].enabled && meds[i].nextDue==0)meds[i].nextDue=nextDailyTime(meds[i].hour,meds[i].minute,localNow());
  saveMeds();logEvent("Phone clock synchronized to ESP32 software clock");
  server.send(200,"application/json","{\"ok\":true}");
}
void handleGetMeds(){
  JsonDocument d;JsonArray a=d["items"].to<JsonArray>();
  for(int i=0;i<medCount;i++){JsonObject o=a.add<JsonObject>();o["id"]=meds[i].id;o["name"]=meds[i].name;o["hour"]=meds[i].hour;o["minute"]=meds[i].minute;o["intervalMin"]=meds[i].intervalMin;o["maxRunSec"]=meds[i].maxRunSec;o["enabled"]=meds[i].enabled;}
  String out;serializeJson(d,out);server.send(200,"application/json",out);
}
void handleAddMed(){
  JsonDocument d;if(deserializeJson(d,server.arg("plain"))){server.send(400,"application/json","{\"ok\":false}");return;}
  String name=d["name"]|"Medicine";int h=d["hour"]|8,mn=d["minute"]|0,iv=d["intervalMin"]|1440,mx=d["maxRunSec"]|5;
  if(!name.length()||h<0||h>23||mn<0||mn>59||iv<0||iv>10080||mx<1||mx>30||medCount>=MAX_MEDS){server.send(400,"application/json","{\"ok\":false,\"error\":\"invalid/full\"}");return;}
  Medication &m=meds[medCount++];m.id=(int)(millis()&0x7fffffff);m.name=name;m.hour=h;m.minute=mn;m.intervalMin=iv;m.maxRunSec=mx;m.enabled=d["enabled"]|true;m.lastDose=0;m.nextDue=timeValid?nextDailyTime(h,mn,localNow()):0;
  saveMeds();logEvent("Medication schedule saved: "+name);
  server.send(200,"application/json","{\"ok\":true}");
}
void handleDeleteMed(){
  JsonDocument d;if(deserializeJson(d,server.arg("plain"))){server.send(400,"application/json","{\"ok\":false}");return;}
  int id=d["id"]|-1;for(int i=0;i<medCount;i++)if(meds[i].id==id){
    if(motorOn&&activeMed==i){server.send(409,"application/json","{\"ok\":false,\"error\":\"motor active\"}");return;}
    for(int j=i;j<medCount-1;j++)meds[j]=meds[j+1];medCount--;saveMeds();break;
  }
  server.send(200,"application/json","{\"ok\":true}");
}
void handleLeds(){
  JsonDocument d;if(deserializeJson(d,server.arg("plain"))){server.send(400,"application/json","{\"ok\":false}");return;}
  JsonArray a=d["items"].as<JsonArray>();
  for(JsonObject o:a){int i=o["id"]|-1;if(i<0||i>2)continue;ledOn[i]=o["on"]|false;if(o["name"].is<const char*>())ledName[i]=String((const char*)o["name"]);applyLed(i);}
  saveLeds();server.send(200,"application/json","{\"ok\":true}");
}
void setup(){
  Serial.begin(115200);
  setenv("TZ","UTC0",1); tzset();
  pinMode(PIN_RELAY,OUTPUT);relayWrite(false);
  pinMode(PIN_DROP,INPUT_PULLUP);
  for(int i=0;i<3;i++){pinMode(LED_PINS[i],OUTPUT);digitalWrite(LED_PINS[i],LOW);}
  prefs.begin("nova-pro",false);lastEvent=prefs.getString("lastEvent","No event yet");loadMeds();loadLeds();
  for(int i=0;i<3;i++)applyLed(i);
  Wire.begin(PIN_SDA,PIN_SCL);
  sensorFound=particleSensor.begin(Wire,I2C_SPEED_FAST);
  if(sensorFound){
    particleSensor.setup(60,4,2,100,411,4096);
    particleSensor.setPulseAmplitudeRed(0x1F);
    particleSensor.setPulseAmplitudeIR(0x1F);
    particleSensor.setPulseAmplitudeGreen(0);
    particleSensor.clearFIFO();
    Serial.println("MAX30102 found");
  } else Serial.println("ERROR: MAX30102 not detected. Check 3V3/GND/SDA/SCL and I2C pins.");
  WiFi.mode(WIFI_AP);
  bool ok=WiFi.softAP(AP_SSID,AP_PASS,1,false,4);
  Serial.println(ok?"NOVA-CARE AP started":"AP start failed");
  Serial.print("Connect phone to ");Serial.println(AP_SSID);
  Serial.print("Password: ");Serial.println(AP_PASS);
  Serial.print("Device IP: ");Serial.println(WiFi.softAPIP());
  server.on("/status",HTTP_GET,sendStatus);
  server.on("/wear",HTTP_POST,handleWear);
  server.on("/time",HTTP_POST,handleTime);
  server.on("/medications",HTTP_GET,handleGetMeds);
  server.on("/medications",HTTP_POST,handleAddMed);
  server.on("/medications/delete",HTTP_POST,handleDeleteMed);
  server.on("/leds",HTTP_POST,handleLeds);
  server.begin();
}
void loop(){
  server.handleClient();
  updateHeart();
  checkDropAndTimeout();
  checkSchedule();
  delay(3);
}

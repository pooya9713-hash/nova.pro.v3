package com.nova.care

import android.os.Bundle
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.graphics.Canvas
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import android.content.Context

class MainActivity : AppCompatActivity() {
    private val bg=Color.rgb(7,19,33); private val panel=Color.rgb(16,35,55)
    private val cyan=Color.rgb(25,184,200); private val white=Color.WHITE; private val muted=Color.rgb(151,174,194)
    private val io=Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("nova",Context.MODE_PRIVATE) }
    private var host="192.168.4.1"; private var wearing=false; private var connected=false
    private var bpm=0; private var signal="--"; private var lastEvent="هنوز رویدادی ثبت نشده"
    private val samples= mutableListOf<Float>()
    private lateinit var body: LinearLayout; private lateinit var topStatus: TextView
    private lateinit var hostInput: EditText
    private val ledNames= arrayOf("چراغ اتاق","چراغ خواب","چراغ راهرو")
    private val ledStates= booleanArrayOf(false,false,false)
    private val medList= mutableListOf<JSONObject>()
    private var page="home"
    private var autoTimeSyncSent=false
    private var pollRunnable: Runnable?=null
    private val handler=android.os.Handler(mainLooper)

    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState)
        loadLocal()
        host=prefs.getString("host","192.168.4.1") ?: "192.168.4.1"
        buildShell(); showHome(); poll()
        handler.postDelayed(object:Runnable{override fun run(){refresh();handler.postDelayed(this,2500)}},2500)
    }
    private fun buildShell(){
        val outer=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setBackgroundColor(bg)}
        val header=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(20,18,20,12)}
        header.addView(txt("NOVA CARE",24,cyan,true)); header.addView(txt("SMART PATIENT & HOME SYSTEM",10,muted,true))
        topStatus=txt("● در حال اتصال به NOVA",12,muted); header.addView(topStatus)
        outer.addView(header)
        val scroll=ScrollView(this); body=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(16,8,16,20)}
        scroll.addView(body); outer.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
        val nav=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;setPadding(5,5,5,5);setBackgroundColor(panel)}
        listOf("خانه","قلب","دارو","خانه‌هوشمند","تنظیمات").forEachIndexed{idx,s->
            val b=TextView(this).apply{text=s;textSize=11f;gravity=Gravity.CENTER;setTextColor(if(idx==0)cyan else muted);setPadding(3,14,3,14);setOnClickListener{when(idx){0->showHome();1->showHeart();2->showMeds();3->showDevices();4->showSettings()}}}
            nav.addView(b,LinearLayout.LayoutParams(0,-2,1f))
        }
        outer.addView(nav);setContentView(outer)
    }
    private fun txt(s:String,size:Int,color:Int,bold:Boolean=false)=TextView(this).apply{text=s;textSize=size.toFloat();setTextColor(color);if(bold)setTypeface(null,1);setPadding(2,5,2,5)}
    private fun card():LinearLayout{
        val shape=GradientDrawable().apply {
            setColor(panel)
            cornerRadius=dp(18).toFloat()
            setStroke(dp(1),Color.rgb(34,58,78))
        }
        return LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(dp(15),dp(12),dp(15),dp(12))
            background=shape
            elevation=dp(2).toFloat()
            val lp=LinearLayout.LayoutParams(-1,-2)
            lp.bottomMargin=dp(12)
            layoutParams=lp
        }
    }
    private fun dp(v:Int)= (v*resources.displayMetrics.density).toInt()
    private fun section(title:String){body.addView(txt(title,18,cyan,true))}
    private fun addCard(vararg views:View){val c=card();views.forEach{c.addView(it)};body.addView(c)}
    private fun button(label:String, action:()->Unit):MaterialButton=MaterialButton(this).apply{text=label;cornerRadius=18;setBackgroundColor(cyan);setTextColor(Color.rgb(4,22,34));setOnClickListener{action()}}
    private fun edit(hint:String,value:String=""):EditText=EditText(this).apply{this.hint=hint;setText(value);setTextColor(white);setHintTextColor(muted);setSingleLine(true);setPadding(12,5,12,5)}
    private fun clear(){body.removeAllViews()}
    private fun showHome(){page="home";clear();section("نمای کلی")
        addCard(txt("وضعیت دستگاه",13,muted),txt(if(connected)"متصل به NOVA-CARE" else "در انتظار اتصال Wi-Fi",20,white,true),txt("IP  $host",12,muted),button("همگام‌سازی خودکار") { syncTime() })
        addCard(txt("ضربان قلب",13,muted),txt(if(bpm>0)"$bpm BPM" else "-- BPM",32,white,true),txt("سیگنال: $signal",12,muted),txt("وضعیت پوشیدن سنسور: "+if(wearing)"روی دست" else "خارج از دست / غیرفعال",12,muted),button(if(wearing)"توقف پایش" else "شروع پایش") {wearing=!wearing;post("/wear",JSONObject().put("wearing",wearing));showHome()})
        addCard(txt("خلاصه سامانه",13,muted),txt("داروهای ثبت‌شده: ${medList.size}",15,white),txt("رویداد اخیر: $lastEvent",12,muted))
        section("دسترسی سریع")
        addCard(button("مدیریت داروها"){showMeds()},button("کنترل وسایل خانه"){showDevices()},button("تنظیمات اتصال"){showSettings()})
    }
    private fun showHeart(){page="heart";clear();section("پایش قلب")
        addCard(txt("ضربان لحظه‌ای",13,muted),txt(if(bpm>0)"$bpm BPM" else "-- BPM",36,white,true),txt("وضعیت: $signal",13,muted))
        val graph=HeartGraph(this,samples);body.addView(graph,LinearLayout.LayoutParams(-1,230))
        addCard(txt("نمودار روند ضربان",14,white,true),txt("نمودار بر اساس نمونه‌های دریافت‌شده از MAX30102 است؛ برای تشخیص پزشکی استفاده نشود.",11,muted))
        addCard(button(if(wearing)"غیرفعال کردن پایش" else "فعال کردن پایش"){wearing=!wearing;post("/wear",JSONObject().put("wearing",wearing));showHeart()})
    }
    private fun showMeds(){page="meds";clear();section("مدیریت دارو")
        addCard(txt("برنامه‌های دارویی روی ESP32 ذخیره می‌شوند.",12,muted),button("＋ افزودن برنامه دارویی"){addMedDialog()})
        medList.forEach{m->
            val row=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
            val label=txt("${m.optString("name")}  •  %02d:%02d".format(m.optInt("hour"),m.optInt("minute")),15,white,true)
            row.addView(label,LinearLayout.LayoutParams(0,-2,1f))
            val del=TextView(this).apply{text="حذف";setTextColor(cyan);setPadding(8,8,8,8);setOnClickListener{post("/medications/delete",JSONObject().put("id",m.optInt("id")));refreshMeds()}}
            row.addView(del);addCard(row,txt("تکرار: ${m.optInt("intervalMin")} دقیقه • وضعیت: "+if(m.optBoolean("enabled"))"فعال" else "غیرفعال",11,muted))
        }
        addCard(txt("تحویل دارو فقط با پالس حسگر تأیید اولیه می‌شود؛ این پالس اثبات‌کننده دوز صحیح نیست.",11,Color.YELLOW))
    }
    private fun addMedDialog(){
        val box=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(20,5,20,5)}
        val name=edit("نام دارو");val time=edit("ساعت HH:mm","08:00");val interval=edit("فاصله تکرار به دقیقه (۰ فقط یک نوبت)","1440")
        box.addView(name);box.addView(time);box.addView(interval)
        android.app.AlertDialog.Builder(this).setTitle("برنامه جدید دارو").setView(box).setNegativeButton("انصراف",null).setPositiveButton("ذخیره"){_,_->
            val parts=time.text.toString().split(":");val mins=interval.text.toString().toIntOrNull()
            if(name.text.isNullOrBlank()||parts.size!=2||parts.any{it.toIntOrNull()==null}||mins==null||mins<0){toast("اطلاعات نامعتبر است");return@setPositiveButton}
            val h=parts[0].toInt();val m=parts[1].toInt()
            if(h !in 0..23||m !in 0..59){toast("ساعت نامعتبر است");return@setPositiveButton}
            post("/medications",JSONObject().put("name",name.text.toString()).put("hour",h).put("minute",m).put("intervalMin",mins).put("maxRunSec",5).put("enabled",true))
            handler.postDelayed({refreshMeds()},600)
        }.show()
    }
    private fun showDevices(){page="devices";clear();section("خانه هوشمند")
        ledNames.forEachIndexed{i,n->
            val line=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL}
            val label=txt(n,16,white,true);line.addView(label,LinearLayout.LayoutParams(0,-2,1f))
            val sw=Switch(this).apply{isChecked=ledStates[i];setOnCheckedChangeListener{_,v->ledStates[i]=v;sendLeds()}}
            line.addView(sw)
            val rename=TextView(this).apply{text="✎";textSize=20f;setTextColor(cyan);setPadding(10,8,10,8);setOnClickListener{val e=edit("نام وسیله",ledNames[i]);android.app.AlertDialog.Builder(this@MainActivity).setTitle("تغییر نام وسیله").setView(e).setNegativeButton("لغو",null).setPositiveButton("ذخیره"){_,_->ledNames[i]=e.text.toString().ifBlank{ledNames[i]};saveLedNames();sendLeds();showDevices()}.show()}}
            line.addView(rename);addCard(line)
        }
        addCard(txt("نام‌ها در گوشی ذخیره می‌شوند و وضعیت روشن/خاموش روی ESP32 اعمال می‌شود.",11,muted))
    }
    private fun showSettings(){page="settings";clear();section("تنظیمات")
        addCard(txt("اتصال به دستگاه",14,white,true),txt("ابتدا در تنظیمات Wi-Fi گوشی به شبکه NOVA-CARE وصل شو. اندروید اجازه اتصال بی‌صدای برنامه به شبکه را نمی‌دهد.",12,muted))
        hostInput=edit("IP دستگاه",host);addCard(hostInput,button("ذخیره IP و اتصال"){host=hostInput.text.toString().trim();prefs.edit().putString("host",host).apply();refresh()})
        addCard(txt("شبکه Wi-Fi دستگاه: NOVA-CARE",13,white),txt("رمز پیش‌فرض: nova12345",12,muted),txt("آدرس پیش‌فرض: 192.168.4.1",12,muted),button("همگام‌سازی ساعت گوشی با ESP32"){syncTime()})
        addCard(txt("نام وسایل خانه",14,white,true),button("مدیریت نام سه LED"){showDevices()})
        addCard(txt("درباره NOVA Care",14,white,true),txt("نسخه 2.0 • نمونه اولیه آزمایشگاهی • MAX30102 و کنترل‌کننده ESP32-S3",11,muted))
    }
    private fun saveLedNames(){prefs.edit().putString("ledNames",JSONArray(ledNames.toList()).toString()).apply()}
    private fun loadLocal(){val s=prefs.getString("ledNames",null);if(s!=null)try{val a=JSONArray(s);for(i in 0..2)ledNames[i]=a.optString(i,ledNames[i])}catch(_:Exception){}}
    private fun toast(s:String)=Toast.makeText(this,s,Toast.LENGTH_SHORT).show()
    private fun url(path:String)= "http://$host$path"
    private fun req(path:String,body:JSONObject?=null,method:String="GET",done:(String?)->Unit){
        val target=url(path);io.execute{var result:String?=null;try{
            val c=(URL(target).openConnection() as HttpURLConnection).apply{requestMethod=method;connectTimeout=2500;readTimeout=2500}
            if(body!=null){c.doOutput=true;c.setRequestProperty("Content-Type","application/json");c.outputStream.use{it.write(body.toString().toByteArray())}}
            result=c.inputStream.bufferedReader().use{it.readText()};c.disconnect()
        }catch(_:Exception){};runOnUiThread{done(result)}}
    }
    private fun post(path:String,body:JSONObject){req(path,body,"POST"){if(it==null)toast("ارسال فرمان ناموفق بود؛ اتصال Wi-Fi را بررسی کن")}}
    private fun poll(){refresh();refreshMeds()}
    private fun refresh(){
        req("/status"){raw->
            connected=raw!=null
            if(raw!=null)try{val j=JSONObject(raw); if(!j.optBoolean("timeValid") && !autoTimeSyncSent){autoTimeSyncSent=true; syncTime()}; bpm=j.optInt("bpm");signal=j.optString("signal","نامشخص");wearing=j.optBoolean("wearing",wearing);lastEvent=j.optString("lastEvent",lastEvent)
                if(bpm>0){samples.add(bpm.toFloat());if(samples.size>60)samples.removeAt(0)}
                for(i in 0..2){val lo=j.optJSONArray("leds")?.optJSONObject(i);ledStates[i]=lo?.optBoolean("on",false)?:ledStates[i];if(lo!=null && lo.has("name"))ledNames[i]=lo.optString("name",ledNames[i])}
            }catch(_:Exception){}
            topStatus.text=if(connected)"● متصل • $host" else "○ قطع اتصال • در انتظار NOVA-CARE"
            if(page=="home")showHome() else if(page=="heart")showHeart()
        }
    }
    private fun refreshMeds(){req("/medications"){raw->if(raw!=null)try{medList.clear();val a=JSONObject(raw).optJSONArray("items")?:JSONArray();for(i in 0 until a.length())medList.add(a.getJSONObject(i));if(page=="meds")showMeds()}catch(_:Exception){}}}
    private fun sendLeds(){val a=JSONArray();for(i in 0..2)a.put(JSONObject().put("id",i).put("on",ledStates[i]).put("name",ledNames[i]));post("/leds",JSONObject().put("items",a))}
    private fun syncTime(){val epoch=System.currentTimeMillis()/1000L;val offset=java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis())/60000
        post("/time",JSONObject().put("epoch",epoch).put("tzOffsetMin",offset));toast("ارسال ساعت انجام شد")}
    override fun onResume(){super.onResume();loadLocal();handler.postDelayed({refresh()},500)}
    override fun onDestroy(){super.onDestroy();io.shutdown()}
    inner class HeartGraph(ctx:android.content.Context,val data:List<Float>):View(ctx){
        private val p=Paint(3)
        override fun onDraw(c:Canvas){super.onDraw(c);c.drawColor(bg);val left=22f;val top=20f;val w=width-44f;val h=height-45f
            p.color=Color.rgb(42,65,84);p.strokeWidth=1f
            for(i in 0..4)c.drawLine(left,top+h*i/4,left+w,top+h*i/4,p)
            if(data.size<2)return
            val min=(data.minOrNull()?:50f)-8;val max=(data.maxOrNull()?:120f)+8;val range=(max-min).coerceAtLeast(1f)
            p.color=cyan;p.strokeWidth=4f;p.style=Paint.Style.STROKE
            val path=android.graphics.Path()
            data.forEachIndexed{i,v->val x=left+w*i/(data.size-1);val y=top+h-(v-min)/range*h;if(i==0)path.moveTo(x,y)else path.lineTo(x,y)}
            c.drawPath(path,p);p.style=Paint.Style.FILL
        }
    }
}

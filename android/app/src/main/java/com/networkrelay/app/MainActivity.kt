package com.networkrelay.app
import android.app.Activity
import android.os.Bundle
import android.widget.*
import java.net.InetSocketAddress
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import java.security.SecureRandom
import kotlin.concurrent.thread
class MainActivity: Activity() {
 @Volatile private var running=false
 @Volatile private var socket:SSLSocket?=null
 private val queue=java.util.concurrent.LinkedBlockingQueue<String>(8)
 private fun java.io.InputStream.readBytesLimited():ByteArray { val out=java.io.ByteArrayOutputStream(); val buf=ByteArray(256); while(out.size()<1024){val n=read(buf,0,minOf(buf.size,1024-out.size()));if(n<=0)break;out.write(buf,0,n)};return out.toByteArray() }
 private fun hex(b:ByteArray)=b.joinToString(""){ "%02x".format(it.toInt() and 255) }
 private fun random(n:Int)=hex(ByteArray(n).also{SecureRandom().nextBytes(it)})
 override fun onCreate(b:Bundle?) {
  super.onCreate(b)
  val prefs=getSharedPreferences("identity",MODE_PRIVATE)
  val id=prefs.getString("id",null)?:random(16).also{prefs.edit().putString("id",it).commit()}
  val key=prefs.getString("key",null)?:random(32).also{prefs.edit().putString("key",it).commit()}
  val l=LinearLayout(this).apply{orientation=1;setPadding(24,32,24,24)}
  val scroll=ScrollView(this);scroll.addView(l);setContentView(scroll)
  fun label(t:String)=TextView(this).apply{text=t;l.addView(this)}
  fun field(t:String)=EditText(this).apply{label(t);setSingleLine(true);l.addView(this)}
  fun button(t:String)=Button(this).apply{text=t;l.addView(this)}
  val mode=Spinner(this).apply{adapter=ArrayAdapter(this@MainActivity,android.R.layout.simple_spinner_dropdown_item,listOf("Client Mode","Server Mode"));l.addView(this)}
  label("My device ID: $id").setTextIsSelectable(true)
  val secret=label("My pairing key: hidden");secret.setTextIsSelectable(true)
  button("Show / hide my pairing key").setOnClickListener{secret.text=if(secret.text.toString().endsWith("hidden")) "My pairing key: $key" else "My pairing key: hidden"}
  val remote=field("Remote device ID");val rk=field("Remote pairing key").apply{inputType=129}
  val message=field("Message (client only)");val start=button("Connect / Start server");val stop=button("Disconnect");val sendButton=button("Send message")
  val url=field("Approved URL").apply{text.append("https://example.com/")}
  val demo=button("Load approved page"); val page=label("")
  val status=label("Disconnected");val received=label("")
  fun update(t:String){runOnUiThread{status.text=t}}
  demo.setOnClickListener {
   val request=ApprovedPages.requests.entries.firstOrNull{it.value==url.text.toString().trim()}?.key
   if(request==null) update("URL not approved: example.com, example.net or www.iana.org/domains/reserved")
   else if(!running || mode.selectedItemPosition!=0 || !queue.offer(request)) update("Connect first or wait for pending requests")
   else update("Page requested")
  }
  stop.setOnClickListener{stopService(android.content.Intent(this,ServerService::class.java));running=false;try{socket?.close()}catch(_:Exception){};update("Stopping…")}
  sendButton.setOnClickListener{val bytes=message.text.toString().toByteArray(Charsets.UTF_8);if(running && mode.selectedItemPosition==0 && bytes.size in 1..1024 && queue.offer("MSG "+hex(bytes))) message.text.clear() else update("Not queued: check connection or message size")}
  start.setOnClickListener{
   if(running)return@setOnClickListener
   val server=mode.selectedItemPosition==1
   if(server){
    if(android.os.Build.VERSION.SDK_INT>=33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED){requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),41);update("Allow notifications, then press Start again");return@setOnClickListener}
    startForegroundService(android.content.Intent(this,ServerService::class.java));update("Server service requested; check notification");return@setOnClickListener
   }
   val d=if(server)id else remote.text.toString().trim();val k=if(server)key else rk.text.toString().trim()
   if(!d.matches(Regex("[a-f0-9]{32}")) || !k.matches(Regex("[a-f0-9]{64}"))){update("Invalid ID or key");return@setOnClickListener}
   running=true;queue.clear();start.isEnabled=false;mode.isEnabled=false
   thread {
    try{while(running){try{
     val host="myrelay20262026.duckdns.org"
     val raw=java.net.Socket();raw.connect(InetSocketAddress(host,8446),10000)
     ( (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw,host,8446,true) as SSLSocket).use{s->
      socket=s;s.soTimeout=35000;s.sslParameters=s.sslParameters.apply{endpointIdentificationAlgorithm="HTTPS"};s.startHandshake()
      val r=s.inputStream.bufferedReader(Charsets.US_ASCII);val w=s.outputStream.bufferedWriter(Charsets.US_ASCII)
      fun write(t:String){w.write(t);w.newLine();w.flush()}
      write("${if(server) "AGENT" else "CLIENT"} $d $k")
      if(r.readLine()!="READY")throw java.io.IOException("Registration or pairing rejected")
      update(if(server)"Server online" else "Client connected")
      while(running){if(server){val line=r.readLine()?:throw java.io.EOFException();when{line.startsWith("PING ")->write("PONG "+line.substring(5));line=="FETCH DEMO"->{try{val c=java.net.URL("https://example.com/").openConnection() as javax.net.ssl.HttpsURLConnection;c.instanceFollowRedirects=false;c.connectTimeout=4000;c.readTimeout=4000;try{if(c.responseCode!=200) throw java.io.IOException("HTTP error");val bytes=c.inputStream.use{it.readBytesLimited()};write("PAGE "+hex(bytes))}finally{c.disconnect()}}catch(e:Exception){write("PAGE "+hex("Unable to retrieve demo".toByteArray()))}};line.startsWith("MSG ")->{val payload=line.substring(4);val text=payload.chunked(2).map{it.toInt(16).toByte()}.toByteArray().toString(Charsets.UTF_8);runOnUiThread{received.text="Received: $text"};write("ACK $payload")};else->throw java.io.IOException("Invalid response")}}else{val next=queue.poll(10,java.util.concurrent.TimeUnit.SECONDS);write(next?:"PING");val reply=r.readLine()?:throw java.io.EOFException();if(reply=="UNAVAILABLE")throw java.io.IOException("Remote device unavailable");if(reply.startsWith("PAGE ")){val content=reply.substring(5).chunked(2).map{it.toInt(16).toByte()}.toByteArray().toString(Charsets.UTF_8);runOnUiThread{page.text=android.text.Html.fromHtml(content,android.text.Html.FROM_HTML_MODE_LEGACY).toString()}} else if(next!=null)update(if(reply=="DELIVERED")"Message delivered" else "Unexpected reply")}}
     }
    }catch(e:Exception){if(running){update("Retry: ${e.message}");Thread.sleep(3000)}}finally{socket=null}}}finally{running=false;runOnUiThread{start.isEnabled=true;mode.isEnabled=true;status.text="Disconnected"}}
   }
  }
 }
 override fun onDestroy(){running=false;try{socket?.close()}catch(_:Exception){};super.onDestroy()}
}

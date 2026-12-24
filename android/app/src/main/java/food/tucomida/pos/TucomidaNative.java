package food.tucomida.pos;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.Toast;

/**
 * Native bridge from TuComida POS web pages into Android:
 *   print()                     -> Android print dialog (Save as PDF / printer)
 *   saveDataUrl(dataUrl, name)  -> save generated CSV/JSON/image to Downloads
 *   openExternal(url)           -> hand tel:, mailto:, wa.me, external URLs to system apps
 *
 * Also provides DOCUMENT_START_SCRIPT (injecting the navigator.bluetooth polyfill
 * backed by TucomidaBlePrinter) and PAGE_SCRIPT (app-feel CSS, print/download/window.open hooks).
 */
public class TucomidaNative {

    public static final String NAME = "TucomidaNative";

    /**
     * Injected before page scripts run (via WebViewCompat.addDocumentStartJavaScript)
     * so bt-printer.js detects navigator.bluetooth immediately on load.
     * Also safe to re-run idempotently inside PAGE_SCRIPT as a fallback.
     */
    public static final String BLE_POLYFILL_SCRIPT =
        "(function(){if(window.__tcBlePolyfill)return;window.__tcBlePolyfill=true;"
            + "if(!window." + TucomidaBlePrinter.NAME + "||!window." + TucomidaBlePrinter.NAME + ".isAvailable())return;"
            + "var bridge=window." + TucomidaBlePrinter.NAME + ";"
            + "var nextCb=1;var cbs={};var devices={};"
            + "function call(fn){return new Promise(function(res,rej){var id=nextCb++;cbs[id]={res:res,rej:rej};try{fn(id);}catch(e){delete cbs[id];rej(e);}});}"
            + "window.__tcBleResolve=function(id,ok,payload){var cb=cbs[id];if(!cb)return;delete cbs[id];if(ok){cb.res(payload);}else{var msg=String(payload||'BLE error');var err=new Error(msg);if(msg==='AbortError'||msg.indexOf('AbortError')===0){err.name='AbortError';}cb.rej(err);}};"
            + "window.__tcBleDisconnected=function(id){var d=devices[id];if(d&&d.gatt){d.gatt.connected=false;d._services=null;var ls=d._listeners.slice();for(var i=0;i<ls.length;i++){try{ls[i]();}catch(e){}}}};"
            + "function bufToB64(data){var bytes;if(data instanceof Uint8Array){bytes=data;}else if(ArrayBuffer.isView(data)){bytes=new Uint8Array(data.buffer,data.byteOffset,data.byteLength);}else if(data instanceof ArrayBuffer){bytes=new Uint8Array(data);}else{bytes=new Uint8Array(0);}var bin='';var chunk=0x4000;for(var i=0;i<bytes.length;i+=chunk){var sub=bytes.subarray(i,i+chunk);bin+=String.fromCharCode.apply(null,sub);}return btoa(bin);}"
            + "function wrapChar(dev,svcUuid,cInfo){var c={uuid:cInfo.uuid,properties:{write:!!cInfo.write,writeWithoutResponse:!!cInfo.writeWithoutResponse}};"
            + "c.writeValueWithResponse=function(data){return call(function(id){bridge.writeCharacteristic(dev.id,svcUuid,c.uuid,bufToB64(data),true,id);});};"
            + "c.writeValueWithoutResponse=function(data){return call(function(id){bridge.writeCharacteristic(dev.id,svcUuid,c.uuid,bufToB64(data),false,id);});};"
            + "c.writeValue=function(data){return c.properties.write?c.writeValueWithResponse(data):c.writeValueWithoutResponse(data);};"
            + "return c;}"
            + "function wrapService(dev,sInfo){var s={uuid:sInfo.uuid,getCharacteristics:function(){var out=[];var list=sInfo.characteristics||[];for(var i=0;i<list.length;i++){out.push(wrapChar(dev,sInfo.uuid,list[i]));}return Promise.resolve(out);}};return s;}"
            + "function getOrCreateDevice(info){var id=String(info.id);var d=devices[id];if(d){if(info.name)d.name=info.name;return d;}"
            + "d={id:id,name:info.name||'',_listeners:[],_services:null,"
            + "addEventListener:function(ev,fn){if(ev==='gattserverdisconnected'&&typeof fn==='function'&&this._listeners.indexOf(fn)<0){this._listeners.push(fn);}},"
            + "removeEventListener:function(ev,fn){if(ev==='gattserverdisconnected'){var idx=this._listeners.indexOf(fn);if(idx>=0)this._listeners.splice(idx,1);}}};"
            + "d.gatt={connected:false,"
            + "connect:function(){return call(function(cbId){bridge.connect(d.id,cbId);}).then(function(svcs){d.gatt.connected=true;d._services=svcs||[];return d.gatt;});},"
            + "disconnect:function(){try{bridge.disconnect(d.id);}catch(e){}d.gatt.connected=false;d._services=null;},"
            + "getPrimaryService:function(u){var target=String(u||'').toLowerCase();var list=d._services||[];for(var i=0;i<list.length;i++){if(String(list[i].uuid||'').toLowerCase()===target){return Promise.resolve(wrapService(d,list[i]));}}return Promise.reject(new Error('Service not found: '+target));},"
            + "getPrimaryServices:function(){var out=[];var list=d._services||[];for(var i=0;i<list.length;i++){out.push(wrapService(d,list[i]));}return Promise.resolve(out);}};"
            + "devices[id]=d;return d;}"
            + "var ble={requestDevice:function(){return call(function(id){bridge.requestDevice(id);}).then(getOrCreateDevice);},"
            + "getDevices:function(){return call(function(id){bridge.getDevices(id);}).then(function(list){var out=[];if(Array.isArray(list)){for(var i=0;i<list.length;i++){out.push(getOrCreateDevice(list[i]));}}return out;});}};"
            + "try{Object.defineProperty(navigator,'bluetooth',{value:ble,configurable:true,writable:false});}catch(e){try{navigator.bluetooth=ble;}catch(e2){}}"
            + "})();";

    /**
     * Runs after every page load. Installs BLE polyfill fallback, app-feel CSS,
     * viewport lock, window.print(), window.open() external routing, and download name tracking.
     */
    public static final String PAGE_SCRIPT =
        BLE_POLYFILL_SCRIPT
            + "(function(){if(window.__tcBtLateInit)return;window.__tcBtLateInit=true;"
            + "if(window.TC_BT_PRINTER){"
            + "var syncFn=function(){if(typeof window._syncBtPrinterBtn==='function'){try{window._syncBtPrinterBtn();}catch(e){}}"
            + "if(typeof window._syncBtPrinterBtnO==='function'){try{window._syncBtPrinterBtnO();}catch(e){}}};"
            + "syncFn();"
            + "try{TC_BT_PRINTER.onStatusChange(syncFn);}catch(e){}"
            + "var pref=typeof TC_BT_PRINTER.isPreferred!=='function'||TC_BT_PRINTER.isPreferred();"
            + "if(TC_BT_PRINTER.isSupported()&&pref&&!TC_BT_PRINTER.isConnected()){"
            + "TC_BT_PRINTER.autoReconnect().then(function(ok){if(ok)syncFn();}).catch(function(){});}"
            + "}})();"
            + "(function(){if(window.__tcShell)return;window.__tcShell=true;"
            + "var st=document.createElement('style');st.id='tc-shell';"
            + "st.textContent='*{-webkit-tap-highlight-color:transparent}"
            + "html,body{overscroll-behavior:none;-webkit-touch-callout:none;-webkit-user-select:none;user-select:none}"
            + "input,textarea,select,[contenteditable],[contenteditable] *{-webkit-user-select:text;user-select:text;-webkit-touch-callout:default}';"
            + "(document.head||document.documentElement).appendChild(st);"
            + "var vp=document.querySelector('meta[name=viewport]');"
            + "if(!vp){vp=document.createElement('meta');vp.name='viewport';(document.head||document.documentElement).appendChild(vp);}"
            + "vp.content='width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover';"
            + "var op=window.print;"
            + "window.print=function(){try{" + NAME + ".print();}catch(e){if(op)op.call(window);}};"
            + "var oo=window.open;"
            + "window.open=function(url,target,features){if(typeof url==='string'&&url){var low=url.toLowerCase();var isExt=low.indexOf('tel:')===0||low.indexOf('mailto:')===0||low.indexOf('whatsapp:')===0||low.indexOf('intent:')===0;"
            + "if(!isExt&&(low.indexOf('http://')===0||low.indexOf('https://')===0)){try{var h=new URL(url,location.href).hostname.toLowerCase();isExt=(h!=='tucomida-pos.web.app'&&h!=='tucomida-pos.firebaseapp.com');}catch(e){}}"
            + "if(isExt){try{" + NAME + ".openExternal(url);return null;}catch(e){}}}"
            + "return oo?oo.apply(window,arguments):null;};"
            + "document.addEventListener('click',function(e){var a=e.target&&e.target.closest?e.target.closest('a[download]'):null;"
            + "if(a){window.__tcDownloadName=a.getAttribute('download');}},true);"
            + "var oc=HTMLAnchorElement.prototype.click;"
            + "HTMLAnchorElement.prototype.click=function(){if(this.hasAttribute('download')){window.__tcDownloadName=this.getAttribute('download');}return oc.apply(this,arguments);};"
            + "})();";

    public static final String DOCUMENT_START_SCRIPT = BLE_POLYFILL_SCRIPT;

    private final Activity activity;
    private final WebView webView;
    private final TucomidaDownloads downloads;
    private final TucomidaAlerts alerts;

    public TucomidaNative(Activity activity, WebView webView, TucomidaDownloads downloads, TucomidaAlerts alerts) {
        this.activity = activity;
        this.webView = webView;
        this.downloads = downloads;
        this.alerts = alerts;
    }

    @JavascriptInterface
    public void startOrderAlarm(String title, String body) {
        if (alerts != null) {
            alerts.startOrderAlarm(title, body);
        }
    }

    @JavascriptInterface
    public void stopOrderAlarm() {
        if (alerts != null) {
            alerts.stopOrderAlarm();
        }
    }

    @JavascriptInterface
    public void notifyOnce(String title, String body) {
        if (alerts != null) {
            alerts.notifyOnce(title, body);
        }
    }

    @JavascriptInterface
    public boolean isBackgroundAlertsActive() {
        return alerts != null && alerts.isMonitoringActive();
    }

    @JavascriptInterface
    public void print() {
        activity.runOnUiThread(() -> {
            PrintManager pm = (PrintManager) activity.getSystemService(Context.PRINT_SERVICE);
            String title = webView.getTitle();
            String job = (title == null || title.trim().isEmpty()) ? "TuComida POS" : title.trim();
            PrintDocumentAdapter adapter = webView.createPrintDocumentAdapter(job);
            pm.print(job, adapter, new PrintAttributes.Builder().build());
        });
    }

    @JavascriptInterface
    public void saveDataUrl(String dataUrl, String name) {
        downloads.saveDataUrl(dataUrl == null ? "" : dataUrl, name);
    }

    @JavascriptInterface
    public void openExternal(String url) {
        if (url == null || url.trim().isEmpty()) {
            return;
        }
        final String trimmed = url.trim();
        activity.runOnUiThread(() -> {
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(trimmed));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                activity.startActivity(intent);
            } catch (ActivityNotFoundException e) {
                Toast.makeText(activity, activity.getString(R.string.external_app_missing), Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(activity, activity.getString(R.string.external_app_missing), Toast.LENGTH_LONG).show();
            }
        });
    }
}

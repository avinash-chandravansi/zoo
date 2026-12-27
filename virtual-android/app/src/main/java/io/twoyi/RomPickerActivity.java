/* MPL-2.0 */
package io.twoyi;
import android.app.*;
import android.content.Intent;
import android.os.*;
import android.widget.*;
import android.view.View;
import android.util.Log;
import io.twoyi.utils.RomCatalog;
import io.twoyi.ui.SettingsActivity;

public class RomPickerActivity extends Activity {
    private static final int IMPORT=440;
    private static final int[] SDKS={27,28,29,30,31,32,33,34,35,36};
    private static final String[] NAMES={"8.1","9","10","11","12","12L","13","14","15","16"};
    private LinearLayout layout; private TextView status; private Spinner versions; private boolean busy;
    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        if(Render2Activity.hasLaunched || TwoyiStatusManager.getInstance().isStarted()){startActivity(new Intent(this,Render2Activity.class));finish();return;}
        // The virtual phone's camera is fed from this phone's camera.
        if(checkSelfPermission(android.Manifest.permission.CAMERA)!=android.content.pm.PackageManager.PERMISSION_GRANTED)requestPermissions(new String[]{android.Manifest.permission.CAMERA},441);
        ScrollView scroll=new ScrollView(this);layout=new LinearLayout(this);layout.setOrientation(1);
        int p=(int)(20*getResources().getDisplayMetrics().density);layout.setPadding(p,p,p,p);scroll.addView(layout);setContentView(scroll);
        TextView title=new TextView(this);title.setText("PocketDroid");title.setTextSize(25);layout.addView(title);
        status=new TextView(this);layout.addView(status);versions=new Spinner(this);layout.addView(versions);refresh();
        Spinner fps=new Spinner(this);layout.addView(fps);String[] speeds={"30 FPS","45 FPS","60 FPS","90 FPS","120 FPS"};int[] values={30,45,60,90,120};
        fps.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,speeds));
        int preferred=getSharedPreferences("runtime",MODE_PRIVATE).getInt("fps",60);
        for(int i=0;i<values.length;i++)if(values[i]==preferred)fps.setSelection(i);
        fps.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
            public void onNothingSelected(AdapterView<?> a){}
            public void onItemSelected(AdapterView<?> a,View v,int pos,long id){getSharedPreferences("runtime",MODE_PRIVATE).edit().putInt("fps",values[pos]).apply();}
        });
        button("Start selected Android",()->{int sdk=SDKS[versions.getSelectedItemPosition()];
            if(!RomCatalog.available(this,sdk)){message("ROM unavailable. Import a trusted Twoyi-compatible ARM64 rootfs. A stock AOSP image will not work.");return;}
            task("Preparing Android",()->RomCatalog.activate(this,sdk),()->{startActivity(new Intent(this,Render2Activity.class));finish();});
        });
        button("Import compatible ROM (.7z)",()->{Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT);i.setType("*/*");i.addCategory(Intent.CATEGORY_OPENABLE);startActivityForResult(i,IMPORT);});
        button("Diagnostics / settings",()->startActivity(new Intent(this,SettingsActivity.class)));
        button("Test host GPU",()->task("Testing graphics",()->Log.i("TwoyiGPU",GpuProbe.describe(this)),()->message(GpuProbe.last)));
        TextView hint=new TextView(this);hint.setText("Android 8.1: original ROM. Other versions: experimental imports only. Profiles keep their own data. Shut down the guest before switching. FPS is a requested limit, not measured performance.");layout.addView(hint);
        if(state!=null)versions.setSelection(state.getInt("selection",0));
    }
    @Override protected void onSaveInstanceState(Bundle b){super.onSaveInstanceState(b);if(versions!=null)b.putInt("selection",versions.getSelectedItemPosition());}
    private void refresh(){int selected=versions.getSelectedItemPosition(),active=RomCatalog.activeSdk(this);String[] labels=new String[SDKS.length];
        for(int i=0;i<SDKS.length;i++)labels[i]="Android "+NAMES[i]+(SDKS[i]==active?" • active":RomCatalog.available(this,SDKS[i])?" • available":" • ROM required");
        versions.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,labels));
        if(selected>=0)versions.setSelection(selected);else for(int i=0;i<SDKS.length;i++)if(SDKS[i]==active)versions.setSelection(i);
        status.setText("Host Android "+Build.VERSION.RELEASE+" / API "+Build.VERSION.SDK_INT+" • "+Build.MODEL);
    }
    private void button(String text,Runnable run){Button b=new Button(this);b.setText(text);b.setOnClickListener(v->{if(!busy)run.run();});layout.addView(b);}
    private void message(String text){new AlertDialog.Builder(this).setMessage(text).setPositiveButton("OK",null).show();}
    private interface Job{void run()throws Exception;}
    private void task(String label,Job job,Runnable success){if(busy)return;busy=true;status.setText(label+"…");versions.setEnabled(false);
        new Thread(()->{Exception failure=null;try{job.run();}catch(Exception e){failure=e;Log.e("TwoyiROM",label,e);}
            final Exception error=failure;runOnUiThread(()->{if(isFinishing()||isDestroyed())return;busy=false;versions.setEnabled(true);refresh();if(error==null)success.run();else message(label+" failed: "+error.getMessage());});},"rom-manager").start();
    }
    @Override protected void onActivityResult(int request,int result,Intent data){super.onActivityResult(request,result,data);
        if(request!=IMPORT||result!=RESULT_OK||data==null||data.getData()==null)return;
        final android.net.Uri uri=data.getData();final int sdk=SDKS[versions.getSelectedItemPosition()];
        new AlertDialog.Builder(this).setTitle("Import Android "+NAMES[versions.getSelectedItemPosition()]).setMessage("Only use trusted Twoyi ports. Imported code runs with this app's permissions.").setPositiveButton("Import",(d,w)->task("Importing ROM",()->RomCatalog.importRom(this,uri,sdk),()->message("ROM imported; boot compatibility is not guaranteed."))).setNegativeButton("Cancel",null).show();
    }
}

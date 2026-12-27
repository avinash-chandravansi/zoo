/* MPL-2.0 */
package io.twoyi;
import android.content.Context;
import android.opengl.*;
import android.content.pm.PackageManager;
public final class GpuProbe {
    public static volatile String last="Not tested";
    public static String describe(Context c){
        EGLDisplay d=EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);EGLContext ctx=EGL14.EGL_NO_CONTEXT;EGLSurface s=EGL14.EGL_NO_SURFACE;
        try{
            if(d==EGL14.EGL_NO_DISPLAY||!EGL14.eglInitialize(d,new int[2],0,new int[2],0))return last="EGL initialization failed";
            EGLConfig[] configs=new EGLConfig[1];int[] count=new int[1];
            int[] attrs={EGL14.EGL_SURFACE_TYPE,EGL14.EGL_PBUFFER_BIT,EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,EGL14.EGL_NONE};
            if(!EGL14.eglChooseConfig(d,attrs,0,configs,0,1,count,0)||count[0]==0)return last="No GLES config";
            ctx=EGL14.eglCreateContext(d,configs[0],EGL14.EGL_NO_CONTEXT,new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE},0);
            s=EGL14.eglCreatePbufferSurface(d,configs[0],new int[]{EGL14.EGL_WIDTH,1,EGL14.EGL_HEIGHT,1,EGL14.EGL_NONE},0);
            if(!EGL14.eglMakeCurrent(d,s,s,ctx))return last="EGL makeCurrent failed";
            return last=GLES20.glGetString(GLES20.GL_VENDOR)+" / "+GLES20.glGetString(GLES20.GL_RENDERER)+" / "+GLES20.glGetString(GLES20.GL_VERSION)+" | host Vulkan advertised="+c.getPackageManager().hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION)+" | guest GPU unverified";
        }finally{if(d!=EGL14.EGL_NO_DISPLAY){EGL14.eglMakeCurrent(d,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT);if(s!=EGL14.EGL_NO_SURFACE)EGL14.eglDestroySurface(d,s);if(ctx!=EGL14.EGL_NO_CONTEXT)EGL14.eglDestroyContext(d,ctx);EGL14.eglTerminate(d);}}
    }
}

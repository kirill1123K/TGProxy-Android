package io.github.tgwsproxy.android;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.PyApplication;

public class App extends PyApplication {
    @Override
    public void onCreate() {
        super.onCreate();  // starts Python
        core().callAttr("configure", getFilesDir().getAbsolutePath());
        UpdateJob.schedule(this);
    }

    static PyObject core() {
        return Python.getInstance().getModule("tgws_bridge");
    }
}

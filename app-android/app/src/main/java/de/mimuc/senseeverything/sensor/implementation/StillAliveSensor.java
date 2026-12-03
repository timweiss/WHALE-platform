package de.mimuc.senseeverything.sensor.implementation;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;

import de.mimuc.senseeverything.db.AppDatabase;
import de.mimuc.senseeverything.sensor.AbstractSensor;

public class StillAliveSensor extends AbstractSensor {

    private static final long serialVersionUID = 1L;

    private long count = -1;

    public StillAliveSensor(Context applicationContext, AppDatabase database) {
        super(applicationContext, database);
        TAG = getClass().getName();
        SENSOR_NAME = "Still Alive";
        FILE_NAME = "stillalive.csv";
        m_FileHeader = "";
    }


    @Override
    public boolean isAvailable(Context context) {
        return true;
    }

    @Override
    public boolean availableForPeriodicSampling() {
        return false;
    }

    @Override
    public void start(Context context) {
        super.start(context);
        Long t = System.currentTimeMillis();
        if (!m_isSensorAvailable)
            return;

        count++;
        if (count % 15 != 0) {
            return;
        }

        onLogDataItem(t, "");

        if (isNetworkAvailable(context)) {
            //WHALELog.d(TAG, "Network available");
            //TODO:
        }
    }

    @Override
    public void stop() {
        closeDataSource();
    }

    private boolean isNetworkAvailable(Context context) {
        ConnectivityManager connectivityManager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo activeNetworkInfo = connectivityManager.getActiveNetworkInfo();
        return activeNetworkInfo != null && activeNetworkInfo.isConnected();
    }
}
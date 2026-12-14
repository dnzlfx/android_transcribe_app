package android.os;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/** JVM stub for local unit tests: stores exactly what the service puts in. */
public class Bundle {
    private final Map<String, Object> values = new HashMap<>();

    public void putStringArrayList(String key, ArrayList<String> value) {
        values.put(key, value);
    }

    public ArrayList<String> getStringArrayList(String key) {
        Object value = values.get(key);
        return value instanceof ArrayList ? (ArrayList<String>) value : null;
    }

    public void putFloatArray(String key, float[] value) {
        values.put(key, value);
    }

    public float[] getFloatArray(String key) {
        return (float[]) values.get(key);
    }
}

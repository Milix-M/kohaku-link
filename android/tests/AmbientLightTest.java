package jp.kohaku.roomlink;

public final class AmbientLightTest {
    public static void main(String[] args) {
        AmbientLight sensor = new AmbientLight();
        assert sensor.lux() == -1 && !sensor.isDark(100_000);

        // A brief shadow does not switch modes. Use the unrounded lux value.
        sensor.observe(0, 100_000);
        sensor.observe(1.1f, 109_999);
        assert !sensor.isDark(120_000);
        sensor.observe(1, 120_000);
        sensor.observe(0.5f, 128_000);
        assert !sensor.isDark(129_999);
        assert sensor.isDark(130_000);

        // The hysteresis band holds the previous state, even after a bright flash.
        sensor.observe(2, 131_000);
        assert sensor.isDark(151_000);
        sensor.observe(100, 151_000);
        sensor.observe(3.9f, 152_999);
        assert sensor.isDark(155_000);
        sensor.observe(4, 155_000);
        assert sensor.isDark(156_999);
        assert !sensor.isDark(157_000);
        sensor.observe(2, 160_000);
        assert !sensor.isDark(180_000);

        // A single reading is enough on a sensor that reports only changes.
        sensor.observe(0, 180_000);
        assert sensor.isDark(190_000);
        sensor.reset();
        assert !sensor.isDark(200_000) && sensor.lux() == -1;
        for (float invalid : new float[]{Float.NaN, Float.POSITIVE_INFINITY, -1f}) {
            sensor.observe(0, 200_000);
            sensor.observe(invalid, 201_000);
            assert sensor.lux() == -1 && !sensor.isDark(220_000);
        }
        System.out.println("PASS  standby light thresholds, timing, hysteresis and missing sensor data");
    }
}

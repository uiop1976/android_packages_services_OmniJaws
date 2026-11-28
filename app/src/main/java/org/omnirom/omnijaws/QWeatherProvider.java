/*
 * Copyright (C) 2026 crDroid Android Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.omnirom.omnijaws;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.net.Uri;
import android.text.TextUtils;
import android.util.Log;

import androidx.preference.PreferenceManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.omnirom.omnijaws.WeatherInfo.DayForecast;

import java.net.HttpURLConnection;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

public class QWeatherProvider extends AbstractWeatherProvider {
    private static final String TAG = "QWeatherProvider";

    private static final int MIN_FORECAST_DAYS = 5;
    private static final int HOURLY_FORECAST_COUNT = 24;
    private static final int MAX_SEARCH_RESULTS = 10;

    private static final String PREF_KEY_GEO_CACHE = "qweather_geo_cache";
    private static final char CACHE_SEP = '\u001F';

    private static final String URL_NOW =
            "https://%s/v7/weather/now?location=%s&unit=%s&lang=%s";
    private static final String URL_DAILY =
            "https://%s/v7/weather/7d?location=%s&unit=%s&lang=%s";
    private static final String URL_HOURLY =
            "https://%s/v7/weather/24h?location=%s&unit=%s&lang=%s";
    private static final String URL_GEO_LOOKUP =
            "https://%s/geo/v2/city/lookup?location=%s&lang=%s&number=%d";
    private static final String URL_AIR_V1 =
            "https://%s/airquality/v1/current/%.2f/%.2f?lang=%s";
    private static final String URL_AIR_V7 =
            "https://%s/v7/air/now?location=%s&lang=%s";

    private String mQweatherSubLocality;

    public static class LocationResult {
        public final String name;
        public final String extra;
        public final double lat;
        public final double lon;

        public LocationResult(String name, String extra, double lat, double lon) {
            this.name = name;
            this.extra = extra;
            this.lat = lat;
            this.lon = lon;
        }
    }

    private static class GeoInfo {
        String city;
        String subLocality;
        TimeZone timeZone;
    }

    public QWeatherProvider(Context context) {
        super(context);
    }

    @Override
    public String getSubLocality() {
        return mQweatherSubLocality != null ? mQweatherSubLocality : super.getSubLocality();
    }

    @Override
    public WeatherInfo getCustomWeather(String id, boolean metric) {
        return handleWeatherRequest(id, metric);
    }

    @Override
    public WeatherInfo getLocationWeather(Location location, boolean metric) {
        String coordinates = String.format(Locale.US, PART_COORDINATES,
                location.getLatitude(), location.getLongitude());
        return handleWeatherRequest(coordinates, metric);
    }

    @Override
    public boolean shouldRetry() {
        return false;
    }

    public static String normalizeHost(String rawHost) {
        if (rawHost == null) {
            return null;
        }
        String host = rawHost.trim();
        if (host.startsWith("https://")) {
            host = host.substring("https://".length());
        } else if (host.startsWith("http://")) {
            host = host.substring("http://".length());
        }
        int slash = host.indexOf('/');
        if (slash >= 0) {
            host = host.substring(0, slash);
        }
        host = host.trim();
        return host.isEmpty() ? null : host;
    }

    public static Map<String, String> buildAuthHeaders(String rawKey) {
        if (rawKey == null) {
            return null;
        }
        String key = rawKey.trim();
        if (key.isEmpty()) {
            return null;
        }
        Map<String, String> headers = new HashMap<>(1);
        if (isJwtToken(key)) {
            headers.put("Authorization", "Bearer " + key);
        } else {
            headers.put("X-QW-Api-Key", key);
        }
        return headers;
    }

    private static boolean isJwtToken(String key) {
        if (!key.startsWith("eyJ")) {
            return false;
        }
        int firstDot = key.indexOf('.');
        int secondDot = firstDot > 0 ? key.indexOf('.', firstDot + 1) : -1;
        return secondDot > firstDot + 1 && secondDot < key.length() - 1;
    }

    public static String getLanguageCode(Context context) {
        Locale locale = context.getResources().getConfiguration().getLocales().get(0);
        if (locale == null) {
            locale = Locale.getDefault();
        }
        String lang = locale.getLanguage();
        String country = locale.getCountry();
        if ("zh".equalsIgnoreCase(lang)) {
            if ("TW".equalsIgnoreCase(country) || "HK".equalsIgnoreCase(country)
                    || "MO".equalsIgnoreCase(country)) {
                return "zh-hant";
            }
            return "zh";
        }
        if ("ja".equalsIgnoreCase(lang) || "ko".equalsIgnoreCase(lang)
                || "de".equalsIgnoreCase(lang) || "fr".equalsIgnoreCase(lang)
                || "es".equalsIgnoreCase(lang) || "it".equalsIgnoreCase(lang)
                || "pt".equalsIgnoreCase(lang) || "ru".equalsIgnoreCase(lang)
                || "nl".equalsIgnoreCase(lang) || "pl".equalsIgnoreCase(lang)
                || "tr".equalsIgnoreCase(lang)) {
            return lang.toLowerCase(Locale.US);
        }
        return "en";
    }

    public static List<LocationResult> searchLocations(Context context, String input) {
        if (TextUtils.isEmpty(input)) {
            return Collections.emptyList();
        }
        String host = normalizeHost(Config.getQweatherHost(context));
        Map<String, String> headers = buildAuthHeaders(Config.getQweatherKey(context));
        if (host == null || headers == null) {
            return Collections.emptyList();
        }

        String lang = getLanguageCode(context);
        String url = String.format(Locale.US, URL_GEO_LOOKUP,
                host, Uri.encode(input.trim()), lang, 20);
        String response = NetworkUtils.downloadUrlMemoryAsString(url, headers);
        if (response == null) {
            return Collections.emptyList();
        }

        List<LocationResult> results = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(response);
            if (!"200".equals(root.optString("code"))) {
                return results;
            }
            JSONArray locations = root.optJSONArray("location");
            if (locations == null) {
                return results;
            }
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < locations.length(); i++) {
                JSONObject item = locations.getJSONObject(i);
                String name = item.optString("name", "");
                if (TextUtils.isEmpty(name)) {
                    continue;
                }
                double lat = parseDouble(item, "lat");
                double lon = parseDouble(item, "lon");
                if (Double.isNaN(lat) || Double.isNaN(lon)) {
                    continue;
                }
                String adm2 = item.optString("adm2", "");
                String adm1 = item.optString("adm1", "");
                String country = item.optString("country", "");
                String dedupKey = name + "|" + adm2 + "|" + adm1 + "|" + country;
                if (!seen.add(dedupKey)) {
                    continue;
                }
                String extra = joinDistinctParts(name, adm2, adm1, country);
                results.add(new LocationResult(name, extra, lat, lon));
                if (results.size() >= MAX_SEARCH_RESULTS) {
                    break;
                }
            }
        } catch (JSONException e) {
            Log.w(TAG, "GeoAPI city search parse failed for: " + input, e);
        }
        return results;
    }

    private static String joinDistinctParts(String primary, String... parts) {
        List<String> list = new ArrayList<>();
        for (String p : parts) {
            if (!TextUtils.isEmpty(p) && !p.equals(primary) && !list.contains(p)) {
                list.add(p);
            }
        }
        return TextUtils.join(", ", list);
    }

    private WeatherInfo handleWeatherRequest(String selection, boolean metric) {
        mQweatherSubLocality = null;

        String host = normalizeHost(Config.getQweatherHost(mContext));
        Map<String, String> headers = buildAuthHeaders(Config.getQweatherKey(mContext));
        if (host == null || headers == null) {
            log(TAG, "missing QWeather host or API key");
            return null;
        }

        double[] coords = AirQualityProvider.parseCoords(selection);
        if (coords == null) {
            Log.w(TAG, "could not parse coordinates from '" + selection + "'");
            return null;
        }

        double lat = coords[0];
        double lon = coords[1];
        String locationParam = String.format(Locale.US, "%.2f,%.2f", lon, lat);
        String unit = metric ? "m" : "i";
        String lang = getLanguageCode(mContext);

        String nowUrl = String.format(Locale.US, URL_NOW, host, locationParam, unit, lang);
        String nowResponse = NetworkUtils.downloadUrlMemoryAsString(nowUrl, headers);
        if (nowResponse == null) {
            return null;
        }
        log(TAG, "Now URL = " + nowUrl + " returning: " + nowResponse);

        String dailyUrl = String.format(Locale.US, URL_DAILY, host, locationParam, unit, lang);
        String dailyResponse = NetworkUtils.downloadUrlMemoryAsString(dailyUrl, headers);
        if (dailyResponse == null) {
            return null;
        }
        log(TAG, "Daily URL = " + dailyUrl + " returning: " + dailyResponse);

        try {
            JSONObject nowRoot = new JSONObject(nowResponse);
            if (!checkApiStatus(nowRoot, "now")) {
                return null;
            }
            JSONObject dailyRoot = new JSONObject(dailyResponse);
            if (!checkApiStatus(dailyRoot, "7d")) {
                return null;
            }

            JSONObject now = nowRoot.getJSONObject("now");
            JSONArray dailyArray = dailyRoot.getJSONArray("daily");
            if (dailyArray.length() == 0) {
                throw new JSONException("Empty daily forecast array");
            }

            GeoInfo geo = resolveGeoInfo(host, headers, locationParam, lang);
            TimeZone zone = geo != null && geo.timeZone != null
                    ? geo.timeZone : TimeZone.getDefault();

            String city;
            if (Config.isCustomLocation(mContext)) {
                city = Config.getLocationName(mContext);
                if (TextUtils.isEmpty(city)) {
                    city = geo != null && !TextUtils.isEmpty(geo.city)
                            ? geo.city : getWeatherDataLocality(selection);
                }
                mQweatherSubLocality = null;
            } else if (geo != null && !TextUtils.isEmpty(geo.city)) {
                city = geo.city;
                mQweatherSubLocality = geo.subLocality;
            } else {
                city = getWeatherDataLocality(selection);
            }

            JSONObject today = dailyArray.getJSONObject(0);
            String todayDate = today.optString("fxDate", "");
            long sunrise = parseSunTime(todayDate, today.optString("sunrise", ""), zone);
            long sunset = parseSunTime(todayDate, today.optString("sunset", ""), zone);
            long nowMs = System.currentTimeMillis();
            boolean isDayNow = sunrise > 0 && sunset > sunrise
                    ? (nowMs >= sunrise && nowMs < sunset) : true;

            ArrayList<DayForecast> forecasts = parseDailyForecasts(dailyArray, metric);

            float temperature = (float) parseDouble(now, "temp");
            float humidity = (float) parseDouble(now, "humidity");
            float windSpeed = (float) parseDouble(now, "windSpeed");
            int windDir = (int) Math.round(zeroIfNaN(parseDouble(now, "wind360")));
            int conditionCode = mapIconToCode(now.optString("icon", ""), isDayNow);

            WeatherInfo w = new WeatherInfo(
                    mContext,
                    selection,
                    city,
                    "",
                    conditionCode,
                    temperature,
                    humidity,
                    windSpeed,
                    windDir,
                    metric,
                    forecasts,
                    nowMs);

            double feelsLike = parseDouble(now, "feelsLike");
            if (!Double.isNaN(feelsLike)) {
                w.setFeelsLike((float) feelsLike);
            }
            double pressure = parseDouble(now, "pressure");
            if (!Double.isNaN(pressure)) {
                w.setPressure((float) pressure);
            }
            double visibility = parseDouble(now, "vis");
            if (!Double.isNaN(visibility)) {
                w.setVisibility((float) visibility);
            }
            double dew = parseDouble(now, "dew");
            if (!Double.isNaN(dew)) {
                w.setDewPoint((float) dew);
            }
            double uvi = parseDouble(today, "uvIndex");
            if (!Double.isNaN(uvi)) {
                w.setUvi((float) uvi);
            }
            if (sunrise > 0 && sunset > sunrise) {
                w.setSunrise(sunrise);
                w.setSunset(sunset);
            }

            // Best-effort 24h hourly forecast
            String hourlyUrl = String.format(Locale.US, URL_HOURLY, host, locationParam, unit, lang);
            String hourlyResponse = NetworkUtils.downloadUrlMemoryAsString(hourlyUrl, headers);
            if (hourlyResponse != null) {
                w.setHourlyForecasts(parseHourlyForecasts(
                        hourlyResponse, zone, sunrise, sunset, metric));
            }

            // Best-effort domestic AQI so we avoid overseas Open-Meteo AQI latency when possible
            fetchAirQualityInto(w, host, headers, lat, lon, locationParam, lang);

            log(TAG, "Weather updated: " + w);
            return w;
        } catch (JSONException e) {
            Log.w(TAG, "Received malformed QWeather data (selection = " + selection + ")", e);
        }
        return null;
    }

    private boolean checkApiStatus(JSONObject root, String endpoint) {
        String code = root.optString("code", "");
        if ("200".equals(code)) {
            return true;
        }
        Log.w(TAG, "QWeather " + endpoint + " returned code=" + code);
        if ("401".equals(code) || "402".equals(code) || "403".equals(code)) {
            NetworkUtils.setLastStatus(HttpURLConnection.HTTP_UNAUTHORIZED);
        } else if ("429".equals(code)) {
            NetworkUtils.setLastStatus(429);
        }
        return false;
    }

    private GeoInfo resolveGeoInfo(String host, Map<String, String> headers,
            String locationParam, String lang) {
        String cacheKey = locationParam + "," + lang + "|";
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(mContext);
        String cached = prefs.getString(PREF_KEY_GEO_CACHE, null);
        if (cached != null && cached.startsWith(cacheKey)) {
            String[] parts = cached.substring(cacheKey.length()).split(String.valueOf(CACHE_SEP), -1);
            if (parts.length == 3 && !TextUtils.isEmpty(parts[0])) {
                GeoInfo info = new GeoInfo();
                info.city = parts[0];
                info.subLocality = TextUtils.isEmpty(parts[1]) ? null : parts[1];
                info.timeZone = TextUtils.isEmpty(parts[2]) ? null : TimeZone.getTimeZone(parts[2]);
                return info;
            }
        }

        String url = String.format(Locale.US, URL_GEO_LOOKUP, host, Uri.encode(locationParam), lang, 1);
        String response = NetworkUtils.downloadUrlMemoryAsString(url, headers);
        if (response == null) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(response);
            if (!"200".equals(root.optString("code"))) {
                return null;
            }
            JSONArray locations = root.optJSONArray("location");
            if (locations == null || locations.length() == 0) {
                return null;
            }
            JSONObject loc = locations.getJSONObject(0);
            String name = loc.optString("name", "").trim();
            String adm2 = loc.optString("adm2", "").trim();
            String tzId = loc.optString("tz", "").trim();
            if (TextUtils.isEmpty(name)) {
                return null;
            }

            GeoInfo info = new GeoInfo();
            if (!TextUtils.isEmpty(adm2) && !adm2.equalsIgnoreCase(name)) {
                info.city = adm2;
                info.subLocality = name;
            } else {
                info.city = name;
                info.subLocality = null;
            }
            info.timeZone = TextUtils.isEmpty(tzId) ? null : TimeZone.getTimeZone(tzId);

            String serialized = cacheKey + info.city + CACHE_SEP
                    + (info.subLocality != null ? info.subLocality : "") + CACHE_SEP
                    + tzId;
            prefs.edit().putString(PREF_KEY_GEO_CACHE, serialized).apply();
            return info;
        } catch (JSONException e) {
            Log.w(TAG, "GeoAPI lookup parse failed", e);
            return null;
        }
    }

    private ArrayList<DayForecast> parseDailyForecasts(JSONArray daily, boolean metric)
            throws JSONException {
        ArrayList<DayForecast> result = new ArrayList<>();
        int count = daily.length();
        for (int i = 0; i < count; i++) {
            try {
                JSONObject d = daily.getJSONObject(i);
                double low = parseDouble(d, "tempMin");
                double high = parseDouble(d, "tempMax");
                if (Double.isNaN(low) || Double.isNaN(high)) {
                    continue;
                }
                String date = d.optString("fxDate", "");
                if (!date.matches("\\d{4}-\\d{2}-\\d{2}")) {
                    date = getDay(i);
                }
                int code = mapIconToCode(d.optString("iconDay", ""), true);
                double precipMm = parseDouble(d, "precip");
                float precipAmt = Double.isNaN(precipMm)
                        ? Float.NaN : precipFromMm(precipMm, metric);

                result.add(new DayForecast(
                        (float) low,
                        (float) high,
                        "",
                        code,
                        date,
                        metric).setPrecipitation(Float.NaN, precipAmt));
            } catch (JSONException e) {
                Log.w(TAG, "Invalid daily forecast for index " + i, e);
            }
        }
        if (result.size() < MIN_FORECAST_DAYS) {
            for (int i = result.size(); i < MIN_FORECAST_DAYS; i++) {
                result.add(new DayForecast(0, 0, "", -1, "NaN", metric));
            }
        }
        return result;
    }

    private ArrayList<WeatherInfo.HourlyForecast> parseHourlyForecasts(
            String response, TimeZone zone, long sunriseMs, long sunsetMs, boolean metric) {
        ArrayList<WeatherInfo.HourlyForecast> result = new ArrayList<>();
        try {
            JSONObject root = new JSONObject(response);
            if (!"200".equals(root.optString("code"))) {
                return result;
            }
            JSONArray hourly = root.optJSONArray("hourly");
            if (hourly == null) {
                return result;
            }
            int sunriseMin = minuteOfDay(sunriseMs, zone);
            int sunsetMin = minuteOfDay(sunsetMs, zone);
            Calendar cal = Calendar.getInstance(zone);

            int count = Math.min(hourly.length(), HOURLY_FORECAST_COUNT);
            for (int i = 0; i < count; i++) {
                try {
                    JSONObject h = hourly.getJSONObject(i);
                    double temp = parseDouble(h, "temp");
                    long ts = parseIsoTimestamp(h.optString("fxTime", ""));
                    if (Double.isNaN(temp) || ts <= 0) {
                        continue;
                    }
                    boolean isDay = true;
                    if (sunriseMin >= 0 && sunsetMin > sunriseMin) {
                        cal.setTimeInMillis(ts);
                        int minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
                        isDay = minute >= sunriseMin && minute < sunsetMin;
                    }
                    int code = mapIconToCode(h.optString("icon", ""), isDay);
                    float humidity = (float) parseDouble(h, "humidity");
                    float windSpeed = (float) parseDouble(h, "windSpeed");
                    float pop = (float) parseDouble(h, "pop");
                    double precipMm = parseDouble(h, "precip");
                    float precipAmt = Double.isNaN(precipMm)
                            ? Float.NaN : precipFromMm(precipMm, metric);

                    result.add(new WeatherInfo.HourlyForecast(
                            (float) temp,
                            code,
                            "",
                            ts,
                            humidity,
                            windSpeed,
                            metric).setPrecipitation(pop, precipAmt));
                } catch (JSONException e) {
                    Log.w(TAG, "Invalid hourly forecast for index " + i, e);
                }
            }
        } catch (JSONException e) {
            Log.w(TAG, "Failed to parse hourly response", e);
        }
        return result;
    }

    private void fetchAirQualityInto(WeatherInfo w, String host, Map<String, String> headers,
            double lat, double lon, String locationParam, String lang) {
        // Prefer modern /airquality/v1/current/{lat}/{lon} endpoint
        String v1Url = String.format(Locale.US, URL_AIR_V1, host, lat, lon, lang);
        String v1Resp = NetworkUtils.downloadUrlMemoryAsString(v1Url, headers);
        if (v1Resp != null && parseAirQualityV1(w, v1Resp)) {
            return;
        }
        // Fallback to legacy /v7/air/now for older keys/tiers if available
        String v7Url = String.format(Locale.US, URL_AIR_V7, host, locationParam, lang);
        String v7Resp = NetworkUtils.downloadUrlMemoryAsString(v7Url, headers);
        if (v7Resp != null) {
            parseAirQualityV7(w, v7Resp);
        }
    }

    private boolean parseAirQualityV1(WeatherInfo w, String response) {
        try {
            JSONObject root = new JSONObject(response);
            JSONArray indexes = root.optJSONArray("indexes");
            if (indexes == null || indexes.length() == 0) {
                return false;
            }
            int aqi = -1;
            int fallbackAqi = -1;
            for (int i = 0; i < indexes.length(); i++) {
                JSONObject idx = indexes.getJSONObject(i);
                int val = idx.has("aqi") && !idx.isNull("aqi") ? idx.optInt("aqi", -1) : -1;
                if (val < 0) {
                    continue;
                }
                String code = idx.optString("code", "");
                if ("us-epa".equalsIgnoreCase(code)) {
                    aqi = val;
                    break;
                }
                if (fallbackAqi < 0 || "cn-mee".equalsIgnoreCase(code)) {
                    fallbackAqi = val;
                }
            }
            if (aqi < 0) {
                aqi = fallbackAqi;
            }
            if (aqi < 0) {
                return false;
            }

            float pm25 = Float.NaN;
            float pm10 = Float.NaN;
            JSONArray pollutants = root.optJSONArray("pollutants");
            if (pollutants != null) {
                for (int i = 0; i < pollutants.length(); i++) {
                    JSONObject p = pollutants.getJSONObject(i);
                    String code = p.optString("code", "");
                    JSONObject conc = p.optJSONObject("concentration");
                    if (conc == null) {
                        continue;
                    }
                    double value = parseDouble(conc, "value");
                    if ("pm2p5".equalsIgnoreCase(code)) {
                        pm25 = (float) value;
                    } else if ("pm10".equalsIgnoreCase(code)) {
                        pm10 = (float) value;
                    }
                }
            }
            w.setAirQuality(aqi, AirQualityProvider.SCALE_US, pm25, pm10);
            return true;
        } catch (JSONException e) {
            Log.w(TAG, "Failed to parse QWeather airquality v1 response", e);
            return false;
        }
    }

    private void parseAirQualityV7(WeatherInfo w, String response) {
        try {
            JSONObject root = new JSONObject(response);
            if (!"200".equals(root.optString("code"))) {
                return;
            }
            JSONObject now = root.optJSONObject("now");
            if (now == null) {
                return;
            }
            double aqiDouble = parseDouble(now, "aqi");
            if (Double.isNaN(aqiDouble) || aqiDouble < 0) {
                return;
            }
            float pm25 = (float) parseDouble(now, "pm2p5");
            float pm10 = (float) parseDouble(now, "pm10");
            w.setAirQuality((int) Math.round(aqiDouble), AirQualityProvider.SCALE_US, pm25, pm10);
        } catch (JSONException e) {
            Log.w(TAG, "Failed to parse QWeather air v7 response", e);
        }
    }

    private static long parseSunTime(String fxDate, String hhmm, TimeZone zone) {
        if (TextUtils.isEmpty(fxDate) || TextUtils.isEmpty(hhmm)) {
            return 0L;
        }
        try {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
            fmt.setTimeZone(zone);
            Date d = fmt.parse(fxDate + " " + hhmm);
            return d != null ? d.getTime() : 0L;
        } catch (ParseException e) {
            return 0L;
        }
    }

    private static long parseIsoTimestamp(String fxTime) {
        if (TextUtils.isEmpty(fxTime)) {
            return 0L;
        }
        try {
            return OffsetDateTime.parse(fxTime).toInstant().toEpochMilli();
        } catch (Exception e) {
            return 0L;
        }
    }

    private static int minuteOfDay(long epochMs, TimeZone zone) {
        if (epochMs <= 0) {
            return -1;
        }
        Calendar cal = Calendar.getInstance(zone);
        cal.setTimeInMillis(epochMs);
        return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
    }

    private static double parseDouble(JSONObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) {
            return Double.NaN;
        }
        Object raw = obj.opt(key);
        if (raw instanceof Number) {
            return ((Number) raw).doubleValue();
        }
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            if (s.isEmpty()) {
                return Double.NaN;
            }
            try {
                return Double.parseDouble(s);
            } catch (NumberFormatException e) {
                return Double.NaN;
            }
        }
        return Double.NaN;
    }

    private static double zeroIfNaN(double v) {
        return Double.isNaN(v) ? 0.0 : v;
    }

    private int mapIconToCode(String icon, boolean isDay) {
        if (TextUtils.isEmpty(icon)) {
            return -1;
        }
        switch (icon.trim()) {
            // Sunny / Clear & Clouds
            case "100": return isDay ? 32 : 31;
            case "150": return 31;
            case "101": return isDay ? 28 : 27;
            case "102": return isDay ? 34 : 33;
            case "103": return isDay ? 30 : 29;
            case "153": return 29;
            case "104":
            case "154": return 26;

            // Rain
            case "300":
            case "350": return 11;
            case "301":
            case "351": return 12;
            case "302": return 37;
            case "303": return 4;
            case "304": return 17;
            case "305":
            case "306":
            case "314":
            case "399": return 11;
            case "307":
            case "308":
            case "310":
            case "311":
            case "312":
            case "315":
            case "316":
            case "317":
            case "318": return 12;
            case "309": return 9;
            case "313": return 10;

            // Snow & Sleet
            case "400":
            case "407":
            case "457": return 14;
            case "401":
            case "408":
            case "499": return 16;
            case "402":
            case "403":
            case "409":
            case "410": return 41;
            case "404":
            case "406":
            case "456": return 18;
            case "405": return 5;

            // Fog, Haze & Sand/Dust
            case "500":
            case "502":
            case "511":
            case "512":
            case "513": return 21;
            case "501":
            case "509":
            case "510":
            case "514":
            case "515": return 20;
            case "503":
            case "504":
            case "507":
            case "508": return 19;

            // Temperature extremes
            case "900": return 36;
            case "901": return 25;
            case "999":
            default:
                return -1;
        }
    }
}

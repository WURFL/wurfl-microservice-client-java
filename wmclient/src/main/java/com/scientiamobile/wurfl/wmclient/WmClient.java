/**
 * Copyright 2018 Scientiamobile Inc.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
/*
Copyright 2019 ScientiaMobile Inc. http://www.scientiamobile.com

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
*/
package com.scientiamobile.wurfl.wmclient;

import com.google.gson.Gson;
import com.scientiamobile.wurfl.wmclient.Model.Request;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.http.HttpEntity;
import org.apache.http.HttpResponse;
import org.apache.http.client.ClientProtocolException;
import org.apache.http.client.ResponseHandler;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.apache.http.util.EntityUtils;
import org.apache.http.util.VersionInfo;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static com.scientiamobile.wurfl.wmclient.Model.newRequest;

/**
 * Main class for Java WM client. Performs requests to WURFL Microservice server and handles response.<br>
 * Author(s):  Andrea Castello
 * Date: 19/07/2017.
 */
public class WmClient {

    private final static String DEVICE_ID_CACHE_TYPE = "dId-cache";
    private final static String USERAGENT_CACHE_TYPE = "ua-cache";

    private final String scheme;
    private final String host;
    private final String port;
    private final String baseURI;

    // These are the lists of all static or virtual that can be returned by the running wm server
    private String[] staticCaps;
    private String[] virtualCaps;

    // Requested are used in the lookup requests, accessible via the SetRequested[...] methods.
    // volatile: the arrays are replaced wholesale by the setters and read by lookups on other threads.
    private volatile String[] requestedStaticCaps;
    private volatile String[] requestedVirtualCaps;

    private volatile String[] importantHeaders;

    // Internal caches
    private LRUCache<String, Model.JSONDeviceData> devIDCache; // Maps device ID -> JSONDeviceData
    private LRUCache<String, Model.JSONDeviceData> uaCache; // Maps concat headers (mainly UA) -> JSONDeviceData

    // Cache hit/miss statistics. Atomic counters, since the client is shared across threads.
    private final AtomicLong cacheHitUser = new AtomicLong();
    private final AtomicLong cacheMissUser = new AtomicLong();
    private final AtomicLong cacheHitDevice = new AtomicLong();
    private final AtomicLong cacheMissDevice = new AtomicLong();
    // Unix time (seconds) of the last statistics reset
    private final AtomicLong cacheLastResetTimestamp = new AtomicLong(System.currentTimeMillis() / 1000L);

    // Time of last WURFL.xml file load on server
    private volatile String ltime;
    // Guards the check-then-set on ltime in clearCachesIfNeeded
    private final Object ltimeLock = new Object();

    // Stores the result of time consuming call getAllMakeModel
    Model.JSONMakeModel[] makeModels = new Model.JSONMakeModel[0];
    // Lock object used for MakeModel safety
    private final Object mkMdLock = new Object();

    // List of device manufacturers
    private String[] deviceMakes = new String[0];
    // Lock object used for deviceMakes safety
    private final Object deviceMakesLock = new Object();
    // Map that associates brand name to JSONModelMktName objects
    private Map<String, List<Model.JSONModelMktName>> deviceMakesMap = new HashMap<String, List<Model.JSONModelMktName>>();
    // Map that associates os name to JSONDeviceOsVersions objects
    private Map<String, List<String>> deviceOsVersionsMap = new HashMap<>();
    // List of all device OSes
    private String[] deviceOSes = new String[0];
    // Lock object user for deviceOSes safety
    private final Object deviceOSesLock = new Object();

    // internal http client
    private CloseableHttpClient _internalClient;

    // Shared Gson instance (thread-safe), reused across requests instead of allocating one per call
    static final Gson GSON = new Gson();

    // Default HTTP timeouts, in milliseconds (10s connect, 60s transfer), matching the Go client defaults
    private final static int DEFAULT_CONN_TIMEOUT_MS = 10000;
    private final static int DEFAULT_TRANSFER_TIMEOUT_MS = 60000;
    // Per-request timeout config; volatile so setHTTPTimeout swaps it safely while other threads send requests
    private volatile RequestConfig requestConfig =
            buildRequestConfig(DEFAULT_CONN_TIMEOUT_MS, DEFAULT_TRANSFER_TIMEOUT_MS);

    private WmClient(String scheme, String host, String port, String baseURI, String wmClientUserAgentPrefix) throws WmException {

        this.scheme = scheme;
        this.host = host;
        this.port = port;
        this.baseURI = baseURI;

        if (StringUtils.isEmpty(scheme)) {
            throw new WmException("WM client scheme cannot be empty");
        }

        if (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")) {
            PoolingHttpClientConnectionManager cm = new PoolingHttpClientConnectionManager();
            // Increase max total connection to 200
            cm.setMaxTotal(200);
            // Wrapper clients (e.g. Scala) may prepend their own token; a null prefix means none
            String prefix = (wmClientUserAgentPrefix == null) ? "" : wmClientUserAgentPrefix;
            _internalClient = HttpClients.custom().setConnectionManager(cm)
                    .setUserAgent(getWmClientUserAgent(prefix)).build();
        } else {
            throw new WmException("Invalid connection scheme specified:  [" + scheme + " ]");
        }
    }

    private String createUrl(String path) {
        StringBuilder url = new StringBuilder();
        url.append(scheme).append("://").append(host).append(":").append(port);
        if (StringUtils.isNotEmpty(baseURI)) {
            // Trim stray slashes from the base URI (as Go does) so the URL has no doubled slashes
            url.append("/").append(StringUtils.strip(baseURI, "/"));
        }
        if (!path.startsWith("/")) {
            url.append("/");
        }
        url.append(path);
        return url.toString();
    }

    /**
     * Creates an instance of a WURFL Microservice client
     *
     * @param scheme  protocol scheme
     * @param host    host of the WM server
     * @param port    port of the WM server
     * @param baseURI any base URI which must be added after the host (NOT including the endpoints, which are handled by the client).
     *                This may be useful, for example, with thrird parties VMs (like docker or AWS). Leave empty or null if not needed.
     * @return The instance of the WM client
     * @throws WmException In case a connection error occurs
     */
    public static WmClient create(String scheme, String host, String port, String baseURI) throws WmException {
        return create(scheme, host, port, baseURI, "");
    }

    /**
     * Creates an instance of a WURFL Microservice client that prepends the given token prefix to its
     * own User-Agent header. Intended for wrapper clients (e.g. the Scala client) that need the WM
     * server to tell their traffic apart; application code should use the four-argument create().
     *
     * @param scheme                   protocol scheme
     * @param host                     host of the WM server
     * @param port                     port of the WM server
     * @param baseURI                  any base URI which must be added after the host (NOT including the endpoints, which are handled by the client).
     *                                 This may be useful, for example, with thrird parties VMs (like docker or AWS). Leave empty or null if not needed.
     * @param wmClientUserAgentPrefix  token prepended to this client's User-Agent header (include a trailing space); null or empty means none
     * @return The instance of the WM client
     * @throws WmException In case a connection error occurs
     */
    public static WmClient create(String scheme, String host, String port, String baseURI, String wmClientUserAgentPrefix) throws WmException {

        try {
            WmClient client = new WmClient(scheme, host, port, baseURI, wmClientUserAgentPrefix);
            // Test server connection and save important headers taken using getInfo function
            Model.JSONInfoData info = client.getInfo();

            client.importantHeaders = info.getImportantHeaders();
            client.staticCaps = info.getStaticCaps();
            client.virtualCaps = info.getVirtualCaps();
            Arrays.sort(client.staticCaps);
            Arrays.sort(client.virtualCaps);
            client.ltime = info.ltime;
            return client;
        } catch (WmException e) {
            // Already a WmException with a meaningful message: do not re-wrap it
            throw e;
        } catch (Exception e) {
            throw new WmException("Unable to create wm client: " + e.getMessage(), e);
        }
    }

    private Map<String,String> toLowerKeys(Map<String,String> map){
        Map<String,String> lowerKeysMap = new ConcurrentHashMap<>();
        if (map == null) {
            return lowerKeysMap;
        }

        for(String c: map.keySet()){
            lowerKeysMap.put(c.toLowerCase(), map.get(c));
        }
        return lowerKeysMap;
    }

    private static boolean checkData(Model.JSONInfoData info) {
        // If these are empty there's something wrong, like server returning a json error message or a different data format
        return StringUtils.isNotEmpty(info.getWmVersion()) && StringUtils.isNotEmpty(info.getWurflApiVersion()) && StringUtils.isNotEmpty(info.getWurflInfo())
                && (ArrayUtils.isNotEmpty(info.getStaticCaps()) || ArrayUtils.isNotEmpty(info.getVirtualCaps()));
    }

    /**
     * Gets information about the WURFL microservice server.
     * @return A JSONInfoData instance holding the capabilities exposed from WM server, the headers used for device detection, WURFL file and API version
     * @throws WmException If server cannot send data or incomplete data are sent
     */
    public Model.JSONInfoData getInfo() throws WmException {
        try {
            final HttpGet req = new HttpGet(createUrl("/v2/getinfo/json"));
            req.setConfig(requestConfig);
            Class<Model.JSONInfoData> type = Model.JSONInfoData.class;
            Model.JSONInfoData info = _internalClient.execute(req, new WmDataHandler<>(type));
            if (!(checkData(info))) {
                throw new WmException("Server returned empty data or a wrong json format");
            }
            // Check if cache must be cleared
            clearCachesIfNeeded(info.ltime);
            return info;
        } catch (WmException e) {
            // Already a WmException (e.g. empty or malformed server data): do not re-wrap it
            throw e;
        } catch (Exception e) {
            throw new WmException("Unable to get information from WM server :" + e.getMessage(), e);
        }
    }

    /**
     * GetAllDeviceMakes returns a string array of all devices brand_name capabilities in WM server
     * @return a string array of all devices brand_name capabilities in WM server
     * @throws WmException In case a connection error occurs or malformed data are sent
     */
    public String[] getAllDeviceMakes() throws WmException {

        loadDeviceMakesData();
        // Read the shared reference under the lock: clearCaches()/destroyConnection() can swap or null it concurrently
        synchronized (deviceMakesLock) {
            return deviceMakes;
        }
    }

    /**
     * Gets all the devices model and marketing names for the given make (brand name).
     *
     * @param make a brand name
     * @return An array of {@link com.scientiamobile.wurfl.wmclient.Model.JSONModelMktName} that contain values for model_name
     * and marketing_name (the latter, if available).
     * @throws WmException In case a connection error occurs, malformed data are sent, or the given brand name parameter does not exist in WM server.
     */
    public Model.JSONModelMktName[] getAllDevicesForMake(String make) throws WmException {
        loadDeviceMakesData();

        // Read the shared map under the lock: clearCaches()/destroyConnection() can swap or null it
        // concurrently, so a lock-free containsKey()/get() pair could see a null value and throw.
        List<Model.JSONModelMktName> mdMks;
        synchronized (deviceMakesLock) {
            mdMks = (deviceMakesMap == null) ? null : deviceMakesMap.get(make);
        }
        if (mdMks == null) {
            throw new WmException(String.format("Error getting data from WM server: %s does not exist", make));
        }
        // It is counterintuitive, but providing a zero length array is faster than providing a fixed size one with Java 6+
        return mdMks.toArray(new Model.JSONModelMktName[0]);
    }

    /**
     * Returns an array of all devices device OS names in WURFL Microservice server
     * @return an array of all devices device_os capabilities in WURFL Microservice server
     * @throws WmException In case a connection error occurs or malformed data are sent
     */
    public String[] getAllOSes() throws WmException {
        loadDeviceOsesData();
        return deviceOSes;
    }

    private void loadDeviceOsesData() throws WmException {
        synchronized (deviceOSesLock) {
            if (deviceOSes != null && deviceOSes.length > 0) {
                return;
            }
        }

        try {
            final HttpGet req = new HttpGet(createUrl("/v2/alldeviceosversions/json"));
            req.setConfig(requestConfig);
            Class<Model.JSONDeviceOsVersions[]> type = Model.JSONDeviceOsVersions[].class;
            Model.JSONDeviceOsVersions[] localOSes = _internalClient.execute(req, new WmDataHandler<>(type));

            Map<String, List<String>> dmMap = new HashMap<>();
            Set<String> devOSes = new HashSet<>();
            for (Model.JSONDeviceOsVersions osVer : localOSes) {
                devOSes.add(osVer.osName);

                if (!dmMap.containsKey(osVer.osName)) {
                    dmMap.put(osVer.osName, new ArrayList<>());
                }
                dmMap.get(osVer.osName).add(osVer.osVersion);
            }
            synchronized (deviceOSesLock) {
                deviceOSes = devOSes.toArray(new String[0]);
                deviceOsVersionsMap = dmMap;
            }

        } catch (Exception e) {
            // Catch broadly so a failure after destroyConnection (IllegalStateException from the
            // shut-down pool) is reported as a WmException, as the Javadoc promises
            throw new WmException("An error occurred getting device os name and version data " + e.getMessage(), e);
        }
    }

    /**
     * returns a slice
     *
     * @param osName a device OS name
     * @return an array containing device_os_version for the given os_name
     * @throws WmException In case a connection error occurs or malformed data are sent
     */
    public String[] getAllVersionsForOS(String osName) throws WmException {
        loadDeviceOsesData();
        List<String> osVers;
        synchronized (deviceOSesLock) {
            List<String> cached = deviceOsVersionsMap.get(osName);
            // Copy the cached list rather than mutating it in place: it is shared across threads
            osVers = (cached == null) ? null : new ArrayList<>(cached);
        }
        if (osVers == null) {
            throw new WmException(String.format("Error getting data from WM server: %s does not exist", osName));
        }
        osVers.removeIf(""::equals);
        return osVers.toArray(new String[0]);
    }

    private void loadDeviceMakesData() throws WmException {

        // If deviceMakes cache has values everything has already been loaded, thus we exit
        synchronized (deviceMakesLock) {
            if (this.deviceMakes != null && this.deviceMakes.length > 0) {
                return;
            }
        }

        // No values already loaded, let's do it.
        try {
            final HttpGet req = new HttpGet(createUrl("/v2/alldevices/json"));
            req.setConfig(requestConfig);
            Class<Model.JSONMakeModel[]> type = Model.JSONMakeModel[].class;
            Model.JSONMakeModel[] localMakeModels = _internalClient.execute(req, new WmDataHandler<>(type));

            Map<String, List<Model.JSONModelMktName>> dmMap = new HashMap<>();
            Set<String> devMakes = new HashSet<>();
            for (Model.JSONMakeModel mkModel : localMakeModels) {
                if (!dmMap.containsKey(mkModel.brandName)) {
                    devMakes.add(mkModel.brandName);
                }

                List<Model.JSONModelMktName> mdMkNames = dmMap.get(mkModel.brandName);
                if (mdMkNames == null) {
                    mdMkNames = new ArrayList<>();
                    dmMap.put(mkModel.brandName, mdMkNames);
                }
                mdMkNames.add(Model.newJSONModelMktName(mkModel.modelName, mkModel.marketingName));
            }

            synchronized (deviceMakesLock) {
                this.deviceMakesMap = dmMap;
                this.deviceMakes = devMakes.toArray(new String[0]);
            }
        } catch (Exception e) {
            // Catch broadly so a failure after destroyConnection (IllegalStateException from the
            // shut-down pool) is reported as a WmException, as the Javadoc promises
            throw new WmException("An error occurred getting makes and model data " + e.getMessage(), e);
        }
    }

    /**
     * Performs a device detection against a user agent header
     *
     * @param useragent a user agent header
     * @return An object containing the device capabilities
     * @throws WmException In case any error occurs during device detection
     */
    public Model.JSONDeviceData lookupUseragent(String useragent) throws WmException {

        Map<String, String> headers = new HashMap<>();
        headers.put("User-Agent", useragent);
        Request request = newRequest(headers, this.requestedStaticCaps, this.requestedVirtualCaps, null);
        return internalRequest("/v2/lookupuseragent/json", request, USERAGENT_CACHE_TYPE);
    }

    /**
     * Returns the device matching the given WURFL ID
     *
     * @param wurflId a WURFL device identifier
     * @return An object containing the device capabilities
     * @throws WmException In case any error occurs
     */
    public Model.JSONDeviceData lookupDeviceId(String wurflId) throws WmException {

        // Fail locally on an empty id instead of making a round-trip that the server would reject
        if (StringUtils.isEmpty(wurflId)) {
            throw new WmException("The given WURFL device id is null or empty");
        }

        Request request = newRequest(null, this.requestedStaticCaps, this.requestedVirtualCaps, wurflId);
        return internalRequest("/v2/lookupdeviceid/json", request, DEVICE_ID_CACHE_TYPE);
    }

    /**
     * Performs a device detection using an HTTP request object, as passed from Java Web applications.
     * <p>
     * This method depends on the {@code javax.servlet} API, which is {@code provided}-scoped and not
     * supplied transitively; callers must have a servlet API on their own classpath. It also uses the
     * legacy {@code javax.servlet} namespace, so a {@code jakarta.servlet} request (Tomcat 10+,
     * Spring 6 / Spring Boot 3) cannot be passed to it. Where you only have the headers, or you are on
     * a Jakarta stack, prefer {@link #lookupHeaders(Map)}, which needs no servlet API. For example:
     * <pre>{@code
     * Map<String, String> headers = new HashMap<>();
     * Enumeration<String> names = httpRequest.getHeaderNames();
     * while (names.hasMoreElements()) {
     *     String name = names.nextElement();
     *     headers.put(name, httpRequest.getHeader(name));
     * }
     * JSONDeviceData device = client.lookupHeaders(headers);
     * }</pre>
     *
     * @param httpRequest an instance of HTTPServletRequest
     * @return An object containing the device capabilities
     * @throws WmException In case any error occurs during device detection
     * @see #lookupHeaders(Map)
     */
    public Model.JSONDeviceData lookupRequest(HttpServletRequest httpRequest) throws WmException {

        if (httpRequest == null) {
            throw new WmException("HttpServletRequest cannot be null");
        }

        Map<String, String> reqHeaders = new HashMap<>();
        for (String hname : importantHeaders) {
            String hval = httpRequest.getHeader(hname);
            if (!StringUtils.isEmpty(hval)) {
                reqHeaders.put(hname, hval);
            }
        }

        return internalRequest("/v2/lookuprequest/json", newRequest(reqHeaders, this.requestedStaticCaps,
                this.requestedVirtualCaps, null), USERAGENT_CACHE_TYPE);
    }

    /**
     * Performs a device detection using an HTTP request object, as passed from Java Web applications
     *
     * @param headers headers map
     * @return An object containing the device capabilities
     * @throws WmException In case any error occurs during device detection
     */
    public Model.JSONDeviceData lookupHeaders(Map<String,String> headers) throws WmException {

        Map<String, String> reqHeaders = new HashMap<>();
        Map<String, String> lowerKeyMap = toLowerKeys(headers);
        for (String hname : importantHeaders) {
            String hval = lowerKeyMap.get(hname.toLowerCase());
            if (!StringUtils.isEmpty(hval)) {
                reqHeaders.put(hname, hval);
            }
        }

        Model.JSONDeviceData device = internalRequest("/v2/lookuprequest/json", newRequest(reqHeaders, this.requestedStaticCaps,
                this.requestedVirtualCaps, null), USERAGENT_CACHE_TYPE);
        return device;
    }

    /**
     * Sets the list of static capabilities to be returned from a device detection
     * @param capsList a list of static capabilities to be returned from device detection
     */
    public void setRequestedStaticCapabilities(String[] capsList) {

        if (capsList == null) {
            this.requestedStaticCaps = null;
            this.clearCaches();
            return;
        }

        List<String> stCaps = new ArrayList<String>();
        for (String name : capsList) {
            if (hasStaticCapability(name)) {
                stCaps.add(name);
            }
        }
        this.requestedStaticCaps = stCaps.toArray(new String[0]);
        clearCaches();
    }

    /**
     * Sets the list of virtual capabilities to be returned from a device detection
     * @param vcapsList a list of virtual capabilities to be returned from device detection
     */
    public void setRequestedVirtualCapabilities(String[] vcapsList) {

        if (vcapsList == null) {
            this.requestedVirtualCaps = null;
            this.clearCaches();
            return;
        }

        List<String> vCaps = new ArrayList<>();
        for (String name : vcapsList) {
            if (hasVirtualCapability(name)) {
                vCaps.add(name);
            }
        }
        this.requestedVirtualCaps = vCaps.toArray(new String[0]);
        clearCaches();
    }

    /**
     * Says if this client handles the given static capability
     * @param capName capability name
     * @return true if the given static capability is handled by this client, false otherwise
     */
    public boolean hasStaticCapability(String capName) {
        return ArrayUtils.contains(this.staticCaps, capName);
    }

    /**
     * Says if this client handles the given virtual capability
     * @param capName capability name
     * @return true if the given virtual capability is handled by this client, false otherwise
     */
    public boolean hasVirtualCapability(String capName) {
        return ArrayUtils.contains(this.virtualCaps, capName);
    }

    public void setRequestedCapabilities(String[] capsList) {
        if (capsList == null) {
            this.requestedStaticCaps = null;
            this.requestedVirtualCaps = null;
            this.clearCaches();
            return;
        }

        List<String> capNames = new ArrayList<>();
        List<String> vcapNames = new ArrayList<>();

        for (String name : capsList) {
            if (hasStaticCapability(name)) {
                capNames.add(name);
            } else if (hasVirtualCapability(name)) {
                vcapNames.add(name);
            }
        }
        // Always replace both kinds, as Go does: a kind that received no valid name resets to "all"
        this.requestedStaticCaps = capNames.toArray(new String[0]);
        this.requestedVirtualCaps = vcapNames.toArray(new String[0]);
        clearCaches();
    }

    /**
     * Deallocates all resources used by client. All subsequent usage of client will result in a WmException (you need to create the client again
     * with a call to WmClient.create().
     *
     * @throws WmException In case of closing connection errors.
     */
    public void destroyConnection() throws WmException {
        try {
            clearCaches();
            uaCache = null;
            devIDCache = null;
            makeModels = null;
            deviceMakesMap = null;
            deviceMakes = null;
            deviceOsVersionsMap = null;
            deviceOSes = null;
            _internalClient.close();
        } catch (IOException e) {
            throw new WmException("Unable to close client: " + e.getMessage(), e);
        }
    }

    /**
     * @return All static capabilities handled by this client
     */
    public String[] getStaticCaps() {
        return staticCaps;
    }

    /**
     * @return All the virtual capabilities handled by this client
     */
    public String[] getVirtualCaps() {
        return virtualCaps;
    }

    /**
     * @return list all HTTP headers used for device detection by this client
     */
    public String[] getImportantHeaders() {
        return importantHeaders;
    }

    private Model.JSONDeviceData internalRequest(String path, Request request, String cacheType) throws WmException {

        Model.JSONDeviceData device;
        String cacheKey = null;
        if (DEVICE_ID_CACHE_TYPE.equals(cacheType)) {
            cacheKey = request.getWurflId();
        } else if (USERAGENT_CACHE_TYPE.equals(cacheType)) {
            cacheKey = this.getUserAgentCacheKey(request.getLookupHeaders(), cacheType);
        }

        // First, do a cache lookup
        if (StringUtils.isNotEmpty(cacheType) && StringUtils.isNotEmpty(cacheKey)) {
            if (cacheType.equals(DEVICE_ID_CACHE_TYPE) && devIDCache != null) {
                device = devIDCache.getEntry(request.getWurflId());
                if (device != null) {
                    cacheHitDevice.incrementAndGet();
                    return device;
                }
            } else if (cacheType.equals(USERAGENT_CACHE_TYPE) && uaCache != null) {
                device = uaCache.getEntry(cacheKey);
                if (device != null) {
                    cacheHitUser.incrementAndGet();
                    return device;
                }
            }
        }

        // No device found in cache, let's try a server lookup
        StringEntity requestEntity = new StringEntity(
                GSON.toJson(request),
                ContentType.APPLICATION_JSON);

        HttpPost postMethod = new HttpPost(createUrl(path));
        postMethod.setConfig(requestConfig);
        postMethod.setEntity(requestEntity);

        Class<Model.JSONDeviceData> type = Model.JSONDeviceData.class;
        try {
            device = _internalClient.execute(postMethod, new WmDataHandler<>(type));
            if (StringUtils.isNotEmpty(device.error)) {
                throw new WmException("Unable to complete request to WM server: " + device.error);
            }

            // Check if caches must be cleared before adding a new device
            clearCachesIfNeeded(device.ltime);

            // The lookup reached the server: count a miss (only while caching is enabled for this type)
            if (USERAGENT_CACHE_TYPE.equals(cacheType) && uaCache != null) {
                cacheMissUser.incrementAndGet();
            } else if (DEVICE_ID_CACHE_TYPE.equals(cacheType) && devIDCache != null) {
                cacheMissDevice.incrementAndGet();
            }

            if (cacheType != null) {
                if (cacheType.equals(USERAGENT_CACHE_TYPE) && uaCache != null && !"".equals(cacheKey)) {
                    safePutDevice(uaCache, cacheKey, device);
                } else if (cacheType.equals(DEVICE_ID_CACHE_TYPE) && devIDCache != null && !"".equals(cacheKey)) {
                    safePutDevice(devIDCache, cacheKey, device);
                }
            }
            return device;
        } catch (WmException e) {
            // Already a WmException carrying the server error message: do not re-wrap it
            throw e;
        } catch (Exception e) {
            throw new WmException("Unable to complete request to WM server: " + e.getMessage(), e);
        }
    }

    /**
     * Sets the client cache size
     *
     * @param uaMaxEntries maximum cache dimension
     */
    public void setCacheSize(int uaMaxEntries) {
        this.uaCache = new LRUCache<>(uaMaxEntries);
        this.devIDCache = new LRUCache<>(); // this has the default cache size
    }

    /**
     * Returns This client API version
     * @return This client API version
     */
    public String getApiVersion() {
        return "3.0.0";
    }

    private static RequestConfig buildRequestConfig(int connTimeoutMs, int transferTimeoutMs) {
        // connect = time to establish the connection; socket = inactivity while reading the response.
        // Apache HttpClient has no total-request cap, so this is functional-equivalence, not an exact
        // match of the Go client's whole-request timeout (see WPC-369).
        return RequestConfig.custom()
                .setConnectTimeout(connTimeoutMs)
                .setConnectionRequestTimeout(connTimeoutMs)
                .setSocketTimeout(transferTimeoutMs)
                .build();
    }

    /**
     * Sets the connection and transfer timeouts, in seconds, used by this client on every request.
     * A value &lt;= 0 selects the default (10s for the connection, 60s for the transfer).
     * It is safe to call while other threads use the client: requests already started keep the previous timeouts.
     *
     * @param connection connection timeout in seconds (&lt;= 0 selects the default)
     * @param transfer   transfer timeout in seconds (&lt;= 0 selects the default)
     */
    public void setHTTPTimeout(int connection, int transfer) {
        int connTimeoutMs = (connection > 0) ? connection * 1000 : DEFAULT_CONN_TIMEOUT_MS;
        int transferTimeoutMs = (transfer > 0) ? transfer * 1000 : DEFAULT_TRANSFER_TIMEOUT_MS;
        this.requestConfig = buildRequestConfig(connTimeoutMs, transferTimeoutMs);
    }

    // Package-private: lets same-package tests assert the current timeouts without widening the public API
    RequestConfig getRequestConfig() {
        return requestConfig;
    }

    // Builds this client's HTTP User-Agent: the WM client token
    // ("java-wmclient-api-<version>") followed by the default Apache HttpClient UA.
    // The prefix lets wrapper clients prepend their own token; the internal client passes "".
    // Package-private so same-package tests can assert it without exposing it in the public API.
    String getWmClientUserAgent(String prefix) {
        String apacheUserAgent = VersionInfo.getUserAgent(
                "Apache-HttpClient", "org.apache.http.client", WmClient.class);
        return prefix + "java-wmclient-api-" + getApiVersion() + " " + apacheUserAgent;
    }

    private void clearCaches() {
        if (uaCache != null) {
            uaCache.clear();
        }

        if (devIDCache != null) {
            devIDCache.clear();
        }

        synchronized (deviceMakesLock) {
            makeModels = new Model.JSONMakeModel[0];
            deviceMakes = new String[0];
            deviceMakesMap = new HashMap<>();
        }

        synchronized (deviceOSesLock) {
            deviceOSes = new String[0];
            deviceOsVersionsMap = new HashMap<>();
        }

        // Clearing the caches invalidates the entries the stats describe: reset the counters too.
        resetCacheStats();
    }


    private void clearCachesIfNeeded(String ltime) {
        if (ltime == null) {
            return;
        }
        // Atomic check-then-set so two threads seeing a new ltime do not both fall through
        synchronized (ltimeLock) {
            if (ltime.equals(this.ltime)) {
                return;
            }
            this.ltime = ltime;
        }
        clearCaches();
    }

    private String getUserAgentCacheKey(Map<String, String> headers, String cacheType) throws WmException {
        StringBuilder key = new StringBuilder("");

        if (headers == null && USERAGENT_CACHE_TYPE.equals(cacheType)) {
            throw new WmException("No User-Agent provided");
        }

        // Using important headers array preserves header name order
        if(headers!=null) {
            for (String h : importantHeaders) {
                String headerValue = headers.get(h);
                if (headerValue != null) {
                    key.append(headerValue);
                }
            }
        }
        return key.toString();
    }

    private void safePutDevice(LRUCache<String, Model.JSONDeviceData> cache, String key, Model.JSONDeviceData device) {
        if (cache != null) {
            cache.putEntry(key, device);
        }
    }

    /**
     * Returns the current cache sizes. Cache sizes are returned in an array of two elements, the first element containing the
     * size of the device ID cache and the second element containing the size of the user agent cache.
     * @return a two elements array with the cache sizes
     */
    public int[] getActualCacheSizes() {
        int[] csize = new int[2];

        if (devIDCache != null) {
            csize[0] = devIDCache.size();
        }

        if (uaCache != null) {
            csize[1] = uaCache.size();
        }

        return csize;
    }

    /**
     * Returns a snapshot of the cache hit/miss statistics for the user agent and device ID caches.
     * A hit is counted when a lookup is served from the cache, a miss when it must be fetched from the
     * server; both are counted only while caching is enabled (see {@link #setCacheSize(int)}). The counters
     * are reset by {@link #resetCacheStats()} and whenever the caches are cleared (a change to the requested
     * capabilities or a server data reload). Each counter is read atomically, but the snapshot may reflect a
     * lookup updating a counter concurrently.
     * @return a {@link com.scientiamobile.wurfl.wmclient.Model.JSONStatsData} with the current counters
     */
    public Model.JSONStatsData getCacheStats() {
        return new Model.JSONStatsData(
                cacheHitUser.get(),
                cacheMissUser.get(),
                cacheHitDevice.get(),
                cacheMissDevice.get(),
                cacheLastResetTimestamp.get());
    }

    /**
     * Resets the cache hit/miss counters to zero and stamps the last reset time with the current time.
     * It only resets the statistics; it does not clear the cached data.
     */
    public void resetCacheStats() {
        cacheHitUser.set(0);
        cacheMissUser.set(0);
        cacheHitDevice.set(0);
        cacheMissDevice.set(0);
        cacheLastResetTimestamp.set(System.currentTimeMillis() / 1000L);
    }
}

class WmDataHandler<T> implements ResponseHandler<T> {

    private final Class<T> type;

    WmDataHandler(Class<T> type) {
        this.type = type;
    }

    @Override
    public T handleResponse(HttpResponse res) throws IOException {
        int status = res.getStatusLine().getStatusCode();
        String json;
        if (status >= 200 && status < 300) {
            HttpEntity entity = res.getEntity();

            json = entity != null ? EntityUtils.toString(entity) : null;


            T result = WmClient.GSON.fromJson(json, type);
            return result;
        } else {
            throw new ClientProtocolException("Unexpected response status: " + status);
        }
    }
}

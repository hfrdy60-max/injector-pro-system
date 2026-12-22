using System;
using System.Collections;
using UnityEngine;
using UnityEngine.Networking;

public sealed class InjectorProWifiClient : MonoBehaviour
{
    [Header("ESP32 access point")]
    [SerializeField] private string baseUrl = "http://192.168.4.1";
    [SerializeField] private int liveIntervalMs = 100;
    [SerializeField] private int heartbeatIntervalMs = 1000;

    public bool IsPaired { get; private set; }
    public bool HardwareSessionActive { get; private set; }
    public string Status { get; private set; } = "Not connected";
    public int LastRpm { get; private set; } = 850;
    public int LastPulseUs { get; private set; } = 1100;
    public int PumpPwm { get; private set; } = 0;
    public int InjectorMask { get; private set; } = 15;

    private string token;
    private Coroutine liveRoutine;
    private Coroutine heartbeatRoutine;
    private bool stopping;

    public event Action<string> StatusChanged;

    public void SetTelemetry(int rpm, int pulseUs, int pumpPwm = 0, int mask = 15)
    {
        LastRpm = Mathf.Clamp(rpm, 300, 6500);
        LastPulseUs = Mathf.Clamp(pulseUs, 500, 20000);
        PumpPwm = Mathf.Clamp(pumpPwm, 0, 100);
        InjectorMask = Mathf.Clamp(mask, 1, 15);
    }

    public void Pair()
    {
        if (!gameObject.activeInHierarchy) return;
        StartCoroutine(PairRoutine());
    }

    private IEnumerator PairRoutine()
    {
        SetStatus("Checking ESP32...");
        using (var request = UnityWebRequest.Get(baseUrl + "/api/health"))
        {
            request.timeout = 3;
            yield return request.SendWebRequest();
            if (request.result != UnityWebRequest.Result.Success)
            {
                SetStatus("No ESP32 response. Join INJECTOR-PRO Wi-Fi first.");
                yield break;
            }
        }

        WWWForm form = new WWWForm();
        using (var request = UnityWebRequest.Post(baseUrl + "/api/pair", form))
        {
            request.timeout = 3;
            yield return request.SendWebRequest();
            if (request.result != UnityWebRequest.Result.Success)
            {
                SetStatus("Pair failed: " + request.responseCode + " " + request.error);
                yield break;
            }

            try
            {
                var response = JsonUtility.FromJson<PairResponse>(request.downloadHandler.text);
                if (response == null || string.IsNullOrEmpty(response.token))
                {
                    SetStatus("Invalid pairing response.");
                    yield break;
                }
                token = response.token;
                IsPaired = true;
                SetStatus("Paired. Hardware output is still OFF.");
                if (heartbeatRoutine != null) StopCoroutine(heartbeatRoutine);
                heartbeatRoutine = StartCoroutine(HeartbeatLoop());
            }
            catch (Exception e) { SetStatus("Pair response error: " + e.Message); }
        }
    }

    public void StartHardwareSession()
    {
        if (!IsPaired || HardwareSessionActive) return;
        StartCoroutine(StartRoutine());
    }

    private IEnumerator StartRoutine()
    {
        SetStatus("Requesting manual engine session...");
        WWWForm form = new WWWForm();
        form.AddField("mode", "manual");
        form.AddField("rpm", Mathf.Clamp(LastRpm, 300, 6500));
        form.AddField("pulse_us", Mathf.Clamp(LastPulseUs, 500, 20000));
        form.AddField("mask", InjectorMask);
        form.AddField("count", 0);
        form.AddField("duration_sec", 900);

        using (var request = UnityWebRequest.Post(baseUrl + "/api/start", form))
        {
            AddToken(request);
            request.timeout = 5;
            yield return request.SendWebRequest();
            if (request.result != UnityWebRequest.Result.Success)
            {
                SetStatus("Device start rejected: " + request.responseCode + " " + request.downloadHandler.text);
                yield break;
            }
        }

        HardwareSessionActive = true;
        stopping = false;
        if (liveRoutine != null) StopCoroutine(liveRoutine);
        liveRoutine = StartCoroutine(LiveUpdateLoop());
        SetStatus("Device session accepted. Live stream: 100 ms.");
    }

    private IEnumerator LiveUpdateLoop()
    {
        float interval = Mathf.Max(0.05f, liveIntervalMs / 1000f);
        float nextSendAt = Time.realtimeSinceStartup;
        while (HardwareSessionActive && !stopping)
        {
            WWWForm form = new WWWForm();
            form.AddField("rpm", LastRpm);
            form.AddField("pulse_us", LastPulseUs);
            form.AddField("pump_pwm", PumpPwm);
            form.AddField("mask", InjectorMask);

            using (var request = UnityWebRequest.Post(baseUrl + "/api/live", form))
            {
                AddToken(request);
                request.timeout = 2;
                yield return request.SendWebRequest();

                if (request.result == UnityWebRequest.Result.Success)
                    SetStatus("Device live • 10 Hz • " + LastRpm + " RPM");
                else if (request.responseCode == 409)
                    SetStatus("Waiting for resistance check / injector stage...");
                else
                    SetStatus("Live link issue: " + request.responseCode + " " + request.error);
            }
            nextSendAt += interval;
            float now = Time.realtimeSinceStartup;
            if (nextSendAt < now) nextSendAt = now + interval;
            float delay = nextSendAt - now;
            if (delay > 0f) yield return new WaitForSecondsRealtime(delay);
        }
    }

    private IEnumerator HeartbeatLoop()
    {
        var wait = new WaitForSecondsRealtime(Mathf.Max(0.5f, heartbeatIntervalMs / 1000f));
        while (IsPaired)
        {
            WWWForm form = new WWWForm();
            using (var request = UnityWebRequest.Post(baseUrl + "/api/heartbeat", form))
            {
                AddToken(request);
                request.timeout = 2;
                yield return request.SendWebRequest();
                if (request.result != UnityWebRequest.Result.Success)
                    SetStatus("Heartbeat lost: " + request.error);
            }
            yield return wait;
        }
    }

    public void StopHardwareSession()
    {
        if (!HardwareSessionActive && !IsPaired) return;
        if (liveRoutine != null) StopCoroutine(liveRoutine);
        liveRoutine = null;
        HardwareSessionActive = false;
        stopping = true;
        StartCoroutine(StopRoutine());
    }

    private IEnumerator StopRoutine()
    {
        using (var request = UnityWebRequest.Post(baseUrl + "/api/stop", new WWWForm()))
        {
            request.timeout = 2;
            yield return request.SendWebRequest();
        }
        SetStatus("Device stopped.");
    }

    private void AddToken(UnityWebRequest request)
    {
        if (!string.IsNullOrEmpty(token)) request.SetRequestHeader("X-Token", token);
    }

    private void SetStatus(string value)
    {
        Status = value;
        StatusChanged?.Invoke(value);
    }

    private void OnApplicationPause(bool paused)
    {
        if (paused && HardwareSessionActive) StopHardwareSession();
    }

    private void OnDestroy()
    {
        if (heartbeatRoutine != null) StopCoroutine(heartbeatRoutine);
        if (liveRoutine != null) StopCoroutine(liveRoutine);
    }

    [Serializable]
    private sealed class PairResponse { public string token; }
}

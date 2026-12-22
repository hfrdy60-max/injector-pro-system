using UnityEngine;
using UnityEngine.UI;
using UnityEngine.EventSystems;
using UnityEngine.Rendering;
using System.Collections.Generic;

public sealed class DriveGameBootstrap : MonoBehaviour
{
    private DriveCarController car;
    private InjectorProWifiClient device;
    private Text hudText, deviceText, gearText, armText;
    private bool hardwareArmed;
    private bool gasHeld, brakeHeld, clutchHeld, leftHeld, rightHeld, handbrakeHeld;

    private void Start()
    {
        Application.targetFrameRate = 60;
        QualitySettings.vSyncCount = 0;
        QualitySettings.antiAliasing = 2;
        QualitySettings.shadowDistance = 45f;
        QualitySettings.pixelLightCount = 2;
        BuildWorld();
        BuildCar();
        BuildCamera();
        BuildHud();
        device = gameObject.AddComponent<InjectorProWifiClient>();
        device.StatusChanged += OnDeviceStatus;
    }

    private void Update()
    {
        if (car == null) return;
        float steer = (rightHeld ? 1f : 0f) - (leftHeld ? 1f : 0f);
        car.SetSteering(steer);
        car.SetPedals(gasHeld ? 1f : 0f, brakeHeld ? 1f : 0f, clutchHeld ? 1f : 0f);
        car.SetHandbrake(handbrakeHeld ? 1f : 0f);

        if (hudText != null)
            hudText.text = string.Format(" {0:000} km/h     {1:0000} RPM     PULSE {2} us",
                car.SpeedKmh, car.EngineRpm, car.InjectorPulse);
        if (gearText != null)
            gearText.text = car.Gear == -1 ? "R" : car.Gear == 0 ? "N" : car.Gear.ToString();

        if (device != null)
            device.SetTelemetry(car.InjectorRpm, car.InjectorPulse, 0, 15);
    }

    private void OnDeviceStatus(string status)
    {
        if (deviceText != null) deviceText.text = "ESP32: " + status;
    }

    private void BuildWorld()
    {
        RenderSettings.ambientLight = new Color(0.52f, 0.55f, 0.60f);
        RenderSettings.fog = true;
        RenderSettings.fogColor = new Color(0.55f, 0.62f, 0.70f);
        RenderSettings.fogDensity = 0.0025f;

        CreateCube("Road", new Vector3(0, -0.18f, 140), new Vector3(17, 0.35f, 340), new Color(0.12f, 0.13f, 0.15f));
        CreateCube("Left sidewalk", new Vector3(-9.2f, -0.02f, 140), new Vector3(1.3f, 0.35f, 340), new Color(0.43f, 0.45f, 0.46f));
        CreateCube("Right sidewalk", new Vector3(9.2f, -0.02f, 140), new Vector3(1.3f, 0.35f, 340), new Color(0.43f, 0.45f, 0.46f));
        CreateCube("Ground", new Vector3(0, -0.55f, 140), new Vector3(500, 0.35f, 500), new Color(0.20f, 0.31f, 0.23f));

        for (int z = -20; z < 320; z += 12)
        {
            CreateCube("Lane dash", new Vector3(0, 0.012f, z), new Vector3(0.16f, 0.025f, 5.2f), new Color(0.88f, 0.86f, 0.72f));
            CreateCube("Edge line L", new Vector3(-7.8f, 0.012f, z), new Vector3(0.10f, 0.025f, 11.5f), new Color(0.78f, 0.80f, 0.78f));
            CreateCube("Edge line R", new Vector3(7.8f, 0.012f, z), new Vector3(0.10f, 0.025f, 11.5f), new Color(0.78f, 0.80f, 0.78f));
        }

        Random.InitState(41);
        for (int z = -12; z < 320; z += 18)
        {
            BuildBuilding(-1, z);
            BuildBuilding(1, z + Random.Range(-5, 6));
            if (z % 36 == 0)
            {
                BuildStreetLight(-1, z + 7);
                BuildStreetLight(1, z + 7);
            }
        }

        var sun = new GameObject("Sun").AddComponent<Light>();
        sun.type = LightType.Directional;
        sun.intensity = 1.05f;
        sun.transform.rotation = Quaternion.Euler(48f, -28f, 0f);
        sun.shadows = LightShadows.Soft;
    }

    private void BuildBuilding(int side, float z)
    {
        float width = Random.Range(7f, 13f);
        float height = Random.Range(10f, 28f);
        float depth = Random.Range(11f, 17f);
        float x = side * Random.Range(15f, 23f);
        Color[] palette = {
            new Color(0.48f,0.50f,0.53f), new Color(0.57f,0.49f,0.42f),
            new Color(0.36f,0.43f,0.49f), new Color(0.63f,0.62f,0.57f)
        };
        var building = CreateCube("City block", new Vector3(x, height * 0.5f - 0.05f, z), new Vector3(width, height, depth), palette[Random.Range(0, palette.Length)]);
        building.transform.position += new Vector3(0, 0, 0);
        for (float y = 2.5f; y < height - 1f; y += 3f)
        {
            for (float w = -width * 0.32f; w <= width * 0.32f; w += 2.2f)
            {
                var window = CreateCube("Window", new Vector3(x + w, y, z - depth * 0.505f), new Vector3(1.05f, 1.35f, 0.08f),
                    Random.value > 0.25f ? new Color(0.17f,0.25f,0.31f) : new Color(0.72f,0.68f,0.48f));
                window.transform.SetParent(building.transform, true);
            }
        }
    }

    private void BuildStreetLight(int side, float z)
    {
        float x = side * 8.7f;
        CreateCube("Lamp post", new Vector3(x, 3.2f, z), new Vector3(0.12f, 6.4f, 0.12f), new Color(0.18f,0.20f,0.22f));
        CreateCube("Lamp arm", new Vector3(x - side * 0.55f, 6.2f, z), new Vector3(1.2f, 0.12f, 0.12f), new Color(0.18f,0.20f,0.22f));
        CreateCube("Lamp", new Vector3(x - side * 1.05f, 6.05f, z), new Vector3(0.55f,0.18f,0.38f), new Color(0.95f,0.88f,0.65f));
    }

    private void BuildCar()
    {
        var root = new GameObject("Player Car");
        root.transform.position = new Vector3(0, 0.82f, 0);
        var body = root.AddComponent<Rigidbody>();
        body.mass = 1280f;
        var shell = CreateCube("Body", new Vector3(0, 0, 0), new Vector3(1.85f, 0.48f, 4.1f), new Color(0.78f, 0.12f, 0.08f));
        shell.transform.SetParent(root.transform, false);
        var cabin = CreateCube("Cabin", new Vector3(0, 0.47f, -0.25f), new Vector3(1.48f, 0.72f, 1.85f), new Color(0.10f,0.17f,0.22f));
        cabin.transform.SetParent(root.transform, false);
        var hood = CreateCube("Bonnet", new Vector3(0, 0.25f, 1.15f), new Vector3(1.72f, 0.16f, 1.35f), new Color(0.84f,0.15f,0.10f));
        hood.transform.SetParent(root.transform, false);
        var controller = root.AddComponent<DriveCarController>();
        controller.frontLeft = MakeWheelCollider(root.transform, -0.91f, -0.25f, 1.25f);
        controller.frontRight = MakeWheelCollider(root.transform, 0.91f, -0.25f, 1.25f);
        controller.rearLeft = MakeWheelCollider(root.transform, -0.91f, -0.25f, -1.25f);
        controller.rearRight = MakeWheelCollider(root.transform, 0.91f, -0.25f, -1.25f);
        controller.visualFL = MakeWheelVisual(root.transform, -0.91f, -0.25f, 1.25f);
        controller.visualFR = MakeWheelVisual(root.transform, 0.91f, -0.25f, 1.25f);
        controller.visualRL = MakeWheelVisual(root.transform, -0.91f, -0.25f, -1.25f);
        controller.visualRR = MakeWheelVisual(root.transform, 0.91f, -0.25f, -1.25f);
        car = controller;
    }

    private WheelCollider MakeWheelCollider(Transform parent, float x, float y, float z)
    {
        var go = new GameObject("WheelCollider");
        go.transform.SetParent(parent, false);
        go.transform.localPosition = new Vector3(x, y, z);
        var wheel = go.AddComponent<WheelCollider>();
        wheel.radius = 0.34f;
        wheel.mass = 22f;
        wheel.suspensionDistance = 0.18f;
        wheel.wheelDampingRate = 1.2f;
        JointSpring spring = wheel.suspensionSpring;
        spring.spring = 30000f;
        spring.damper = 4200f;
        spring.targetPosition = 0.5f;
        wheel.suspensionSpring = spring;
        return wheel;
    }

    private Transform MakeWheelVisual(Transform parent, float x, float y, float z)
    {
        var wheel = GameObject.CreatePrimitive(PrimitiveType.Cylinder);
        wheel.name = "Tyre";
        wheel.transform.SetParent(parent, false);
        wheel.transform.localPosition = new Vector3(x, y, z);
        wheel.transform.localRotation = Quaternion.Euler(0, 0, 90);
        wheel.transform.localScale = new Vector3(0.68f, 0.16f, 0.68f);
        var renderer = wheel.GetComponent<Renderer>();
        renderer.material.color = new Color(0.055f,0.06f,0.065f);
        Destroy(wheel.GetComponent<Collider>());
        return wheel.transform;
    }

    private void BuildCamera()
    {
        var cameraObject = new GameObject("Chase Camera");
        var cam = cameraObject.AddComponent<Camera>();
        cam.fieldOfView = 66f;
        cam.nearClipPlane = 0.1f;
        cam.farClipPlane = 500f;
        cameraObject.AddComponent<AudioListener>();
        cameraObject.AddComponent<DriveChaseCamera>().target = car.transform;
    }

    private void BuildHud()
    {
        var eventSystem = FindObjectOfType<EventSystem>();
        if (eventSystem == null)
        {
            var es = new GameObject("EventSystem");
            es.AddComponent<EventSystem>();
            es.AddComponent<StandaloneInputModule>();
        }

        var canvasObject = new GameObject("Drive HUD");
        var canvas = canvasObject.AddComponent<Canvas>();
        canvas.renderMode = RenderMode.ScreenSpaceOverlay;
        canvasObject.AddComponent<CanvasScaler>().uiScaleMode = CanvasScaler.ScaleMode.ScaleWithScreenSize;
        canvasObject.GetComponent<CanvasScaler>().referenceResolution = new Vector2(1920,1080);
        canvasObject.AddComponent<GraphicRaycaster>();

        hudText = MakeText(canvas.transform, "DRIVING DATA", new Vector2(0.02f,0.96f), new Vector2(750,65), 34, TextAnchor.MiddleLeft);
        gearText = MakeText(canvas.transform, "1", new Vector2(0.50f,0.91f), new Vector2(110,90), 58, TextAnchor.MiddleCenter);
        deviceText = MakeText(canvas.transform, "ESP32: not connected", new Vector2(0.98f,0.98f), new Vector2(780,48), 22, TextAnchor.MiddleRight);
        armText = MakeText(canvas.transform, "HARDWARE OUTPUT: OFF", new Vector2(0.98f,0.92f), new Vector2(500,42), 22, TextAnchor.MiddleRight);

        MakeButton(canvas.transform,"PAIR ESP32",new Vector2(0.98f,0.85f),new Vector2(230,70),()=>device.Pair(),null,new Color(0.08f,0.35f,0.45f));
        MakeButton(canvas.transform,"ARM OUTPUT",new Vector2(0.98f,0.77f),new Vector2(230,70),()=>{
            hardwareArmed = !hardwareArmed;
            armText.text = hardwareArmed ? "HARDWARE OUTPUT: ARMED" : "HARDWARE OUTPUT: OFF";
        },null,new Color(0.50f,0.28f,0.05f));
        MakeButton(canvas.transform,"START DEVICE",new Vector2(0.98f,0.69f),new Vector2(230,70),()=>{
            if (hardwareArmed) device.StartHardwareSession();
            else OnDeviceStatus("Output locked: tap ARM OUTPUT first.");
        },null,new Color(0.08f,0.42f,0.20f));
        MakeButton(canvas.transform,"STOP DEVICE",new Vector2(0.98f,0.61f),new Vector2(230,70),()=>device.StopHardwareSession(),null,new Color(0.52f,0.08f,0.10f));

        MakeHoldButton(canvas.transform,"◀",new Vector2(0.07f,0.18f),new Vector2(150,145),v=>leftHeld=v);
        MakeHoldButton(canvas.transform,"▶",new Vector2(0.19f,0.18f),new Vector2(150,145),v=>rightHeld=v);
        MakeButton(canvas.transform,"GEAR −",new Vector2(0.34f,0.18f),new Vector2(145,105),()=>car.ShiftDown(),null,new Color(0.17f,0.20f,0.25f));
        MakeButton(canvas.transform,"GEAR +",new Vector2(0.34f,0.30f),new Vector2(145,105),()=>car.ShiftUp(),null,new Color(0.17f,0.20f,0.25f));
        MakeHoldButton(canvas.transform,"CLUTCH",new Vector2(0.49f,0.18f),new Vector2(150,145),v=>clutchHeld=v);
        MakeHoldButton(canvas.transform,"BRAKE",new Vector2(0.68f,0.18f),new Vector2(165,180),v=>brakeHeld=v);
        MakeHoldButton(canvas.transform,"THROTTLE",new Vector2(0.88f,0.18f),new Vector2(205,230),v=>gasHeld=v);
        MakeHoldButton(canvas.transform,"HANDBRAKE",new Vector2(0.48f,0.38f),new Vector2(150,90),v=>handbrakeHeld=v);
    }

    private static Text MakeText(Transform parent,string value,Vector2 anchor,Vector2 size,int fontSize,TextAnchor alignment)
    {
        var go = new GameObject(value);
        go.transform.SetParent(parent,false);
        var rt = go.AddComponent<RectTransform>();
        rt.anchorMin = rt.anchorMax = anchor;
        rt.pivot = new Vector2(1f,0.5f);
        rt.sizeDelta = size;
        var text = go.AddComponent<Text>();
        text.font = Resources.GetBuiltinResource<Font>("Arial.ttf");
        text.fontSize = fontSize;
        text.alignment = alignment;
        text.color = Color.white;
        text.text = value;
        text.horizontalOverflow = HorizontalWrapMode.Overflow;
        text.verticalOverflow = VerticalWrapMode.Overflow;
        return text;
    }

    private static Button MakeButton(Transform parent,string label,Vector2 anchor,Vector2 size,UnityEngine.Events.UnityAction click,DriveTouchControl touch,Color color)
    {
        var go = new GameObject(label);
        go.transform.SetParent(parent,false);
        var rt = go.AddComponent<RectTransform>();
        rt.anchorMin = rt.anchorMax = anchor;
        rt.pivot = new Vector2(0.5f,0.5f);
        rt.sizeDelta = size;
        var image = go.AddComponent<Image>();
        image.color = color;
        var button = go.AddComponent<Button>();
        button.targetGraphic = image;
        if (click != null) button.onClick.AddListener(click);
        var textGo = new GameObject("Label");
        textGo.transform.SetParent(go.transform,false);
        var tr = textGo.AddComponent<RectTransform>();
        tr.anchorMin = Vector2.zero; tr.anchorMax = Vector2.one; tr.offsetMin = Vector2.zero; tr.offsetMax = Vector2.zero;
        var text = textGo.AddComponent<Text>();
        text.font = Resources.GetBuiltinResource<Font>("Arial.ttf");
        text.text = label;
        text.fontSize = 25;
        text.fontStyle = FontStyle.Bold;
        text.alignment = TextAnchor.MiddleCenter;
        text.color = Color.white;
        return button;
    }

    private static void MakeHoldButton(Transform parent,string label,Vector2 anchor,Vector2 size,System.Action<bool> callback)
    {
        var button = MakeButton(parent,label,anchor,size,null,null,new Color(0.10f,0.17f,0.23f,0.88f));
        var touch = button.gameObject.AddComponent<DriveTouchControl>();
        touch.Bind(callback);
    }

    private static GameObject CreateCube(string name,Vector3 position,Vector3 scale,Color color)
    {
        var go = GameObject.CreatePrimitive(PrimitiveType.Cube);
        go.name = name;
        go.transform.position = position;
        go.transform.localScale = scale;
        go.GetComponent<Renderer>().material.color = color;
        return go;
    }
}

public sealed class DriveChaseCamera : MonoBehaviour
{
    public Transform target;
    public Vector3 offset = new Vector3(0f,4.2f,-8.5f);
    public float followSpeed = 5f;
    private void LateUpdate()
    {
        if (target == null) return;
        Vector3 wanted = target.TransformPoint(offset);
        transform.position = Vector3.Lerp(transform.position,wanted,Time.deltaTime*followSpeed);
        Quaternion look = Quaternion.LookRotation(target.position + target.forward*5f + Vector3.up*1.1f - transform.position);
        transform.rotation = Quaternion.Slerp(transform.rotation,look,Time.deltaTime*followSpeed);
    }
}

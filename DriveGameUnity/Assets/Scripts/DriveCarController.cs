using UnityEngine;

[RequireComponent(typeof(Rigidbody))]
public sealed class DriveCarController : MonoBehaviour
{
    [Header("Wheel colliders")]
    public WheelCollider frontLeft, frontRight, rearLeft, rearRight;
    public Transform visualFL, visualFR, visualRL, visualRR;

    [Header("Drivetrain")]
    public float maxEngineTorque = 260f;
    public float maxBrakeTorque = 2400f;
    public float maxSteerAngle = 30f;
    public float finalDrive = 3.9f;
    public float idleRpm = 850f;
    public float redlineRpm = 6500f;

    [Header("Live controls 0..1")]
    [Range(0,1)] public float throttle;
    [Range(0,1)] public float brake;
    [Range(0,1)] public float clutch = 1f;
    [Range(-1,1)] public float steering;
    [Range(0,1)] public float handbrake;

    public int Gear { get; private set; } = 1; // -1 reverse, 0 neutral, 1..5 forward
    public float EngineRpm { get; private set; } = 850f;
    public float SpeedKmh { get; private set; }
    public float InjectorPulseUs { get; private set; } = 1100f;
    public float EngineLoad { get; private set; }

    private Rigidbody body;
    private readonly float[] ratios = { -3.25f, 0f, 3.20f, 2.10f, 1.48f, 1.12f, 0.88f };
    private float[] wheelRpm = new float[4];

    private void Awake()
    {
        body = GetComponent<Rigidbody>();
        body.mass = 1280f;
        body.drag = 0.015f;
        body.angularDrag = 0.55f;
        body.centerOfMass = new Vector3(0f, -0.45f, 0.05f);
        body.interpolation = RigidbodyInterpolation.Interpolate;
        body.collisionDetectionMode = CollisionDetectionMode.ContinuousDynamic;
    }

    private void FixedUpdate()
    {
        throttle = Mathf.Clamp01(throttle);
        brake = Mathf.Clamp01(brake);
        clutch = Mathf.Clamp01(clutch);
        handbrake = Mathf.Clamp01(handbrake);
        steering = Mathf.Clamp(steering, -1f, 1f);

        float speedMs = Vector3.Dot(body.velocity, transform.forward);
        SpeedKmh = body.velocity.magnitude * 3.6f;

        frontLeft.steerAngle = steering * maxSteerAngle;
        frontRight.steerAngle = steering * maxSteerAngle;

        float avgWheelRpm = (Mathf.Abs(rearLeft.rpm) + Mathf.Abs(rearRight.rpm)) * 0.5f;
        float ratio = ratios[Gear + 1];
        float coupledRpm = Mathf.Abs(avgWheelRpm * ratio * finalDrive);
        float freeRpm = idleRpm + throttle * (redlineRpm - idleRpm);
        float clutchEngagement = 1f - clutch;
        float targetRpm = Gear == 0 || clutch > 0.95f ? freeRpm : Mathf.Lerp(freeRpm, Mathf.Max(idleRpm, coupledRpm), clutchEngagement);
        EngineRpm = Mathf.MoveTowards(EngineRpm, Mathf.Clamp(targetRpm, idleRpm, redlineRpm), Time.fixedDeltaTime * 4200f);

        float rpmTorqueFactor = Mathf.Lerp(0.72f, 1.0f, 1f - Mathf.Abs((EngineRpm - 3600f) / 3600f));
        float driveTorque = throttle * maxEngineTorque * rpmTorqueFactor * Mathf.Abs(ratio) * finalDrive * clutchEngagement;
        if (Gear == 0) driveTorque = 0f;
        if (Gear == -1) driveTorque = -driveTorque;

        rearLeft.motorTorque = driveTorque * 0.5f;
        rearRight.motorTorque = driveTorque * 0.5f;

        float serviceBrake = brake * maxBrakeTorque;
        frontLeft.brakeTorque = serviceBrake * 0.62f;
        frontRight.brakeTorque = serviceBrake * 0.62f;
        rearLeft.brakeTorque = serviceBrake * 0.38f + handbrake * maxBrakeTorque;
        rearRight.brakeTorque = serviceBrake * 0.38f + handbrake * maxBrakeTorque;

        float rolling = Mathf.Clamp01(1f - brake) * 0.02f;
        body.AddForce(-transform.forward * rolling * body.velocity.magnitude, ForceMode.Acceleration);

        EngineLoad = Mathf.Clamp01(throttle * (0.25f + clutchEngagement * 0.75f) + brake * 0.12f);
        InjectorPulseUs = Mathf.Clamp(900f + EngineLoad * 7900f + (EngineRpm / redlineRpm) * 450f, 500f, 10000f);

        UpdateWheelVisual(frontLeft, visualFL);
        UpdateWheelVisual(frontRight, visualFR);
        UpdateWheelVisual(rearLeft, visualRL);
        UpdateWheelVisual(rearRight, visualRR);
    }

    private static void UpdateWheelVisual(WheelCollider wheel, Transform visual)
    {
        if (wheel == null || visual == null) return;
        wheel.GetWorldPose(out Vector3 position, out Quaternion rotation);
        visual.SetPositionAndRotation(position, rotation);
    }

    public void ShiftUp()
    {
        if (clutch < 0.65f) return;
        Gear = Mathf.Min(5, Gear + 1);
    }

    public void ShiftDown()
    {
        if (clutch < 0.65f) return;
        if (Gear == 0 && SpeedKmh > 5f) return;
        if (Gear == 1 && SpeedKmh > 5f) { Gear = 0; return; }
        Gear = Mathf.Max(-1, Gear - 1);
    }

    public void SetNeutral()
    {
        if (clutch >= 0.65f) Gear = 0;
    }

    public void SetPedals(float gas, float brakeValue, float clutchValue)
    {
        throttle = gas;
        brake = brakeValue;
        clutch = clutchValue;
    }

    public void SetSteering(float value) { steering = value; }
    public void SetHandbrake(float value) { handbrake = value; }

    public int InjectorRpm => Mathf.Clamp(Mathf.RoundToInt(EngineRpm), 300, 6500);
    public int InjectorPulse => Mathf.Clamp(Mathf.RoundToInt(InjectorPulseUs), 500, 20000);
}

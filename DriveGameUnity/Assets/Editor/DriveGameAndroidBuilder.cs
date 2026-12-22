#if UNITY_EDITOR
using UnityEditor;
using UnityEditor.Build.Reporting;
using UnityEngine;
using System.IO;

public static class DriveGameAndroidBuilder
{
    [MenuItem("INJECTOR PRO/Build Android APK")]
    public static void BuildAndroid()
    {
        const string output = "Build/INJECTOR_PRO_DRIVE_GAME.apk";
        Directory.CreateDirectory("Build");

        EditorUserBuildSettings.SwitchActiveBuildTarget(BuildTargetGroup.Android, BuildTarget.Android);
        PlayerSettings.productName = "INJECTOR PRO DRIVE";
        PlayerSettings.companyName = "INJECTOR PRO";
        PlayerSettings.applicationIdentifier = "com.hfrdy60.injectorpro.drivegame";
        PlayerSettings.defaultInterfaceOrientation = UIOrientation.LandscapeLeft;
        PlayerSettings.SetScriptingBackend(BuildTargetGroup.Android, ScriptingImplementation.Mono2x);
        PlayerSettings.Android.targetArchitectures = AndroidArchitecture.ARM64;
        PlayerSettings.Android.minSdkVersion = Android最低Sdk();
        PlayerSettings.stripEngineCode = true;
        PlayerSettings.runInBackground = true;

        const string scenePath = "Assets/Scenes/DriveGame.unity";
        if (!File.Exists(scenePath))
        {
            var scene = EditorSceneManager.NewScene(NewSceneSetup.EmptyScene, NewSceneMode.Single);
            new GameObject("DriveGameBootstrap").AddComponent<DriveGameBootstrap>();
            EditorSceneManager.SaveScene(scene, scenePath);
        }

        var options = new BuildPlayerOptions
        {
            scenes = new[] { scenePath },
            locationPathName = output,
            target = BuildTarget.Android,
            options = BuildOptions.None
        };
        BuildReport report = BuildPipeline.BuildPlayer(options);
        if (report.summary.result != BuildResult.Succeeded)
            throw new System.Exception("Android build failed: " + report.summary.result + " errors=" + report.summary.totalErrors);
        Debug.Log("APK created: " + Path.GetFullPath(output) + " size=" + report.summary.totalSize);
    }

    private static AndroidSdkVersions Android最低Sdk()
    {
        return AndroidSdkVersions.AndroidApiLevel23;
    }
}
#endif

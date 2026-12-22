#if UNITY_EDITOR
using UnityEditor;
using UnityEditor.Build.Reporting;
using UnityEditor.SceneManagement;
using UnityEngine;
using System.IO;

public static class DriveGameAndroidBuilder
{
    [MenuItem("INJECTOR PRO/Build Android APK")]
    public static void BuildAndroid()
    {
        string projectRoot = Directory.GetParent(Application.dataPath).FullName;
        string buildDirectory = Path.Combine(projectRoot, "Build");
        string output = Path.Combine(buildDirectory, "INJECTOR_PRO_DRIVE_GAME.apk");
        Directory.CreateDirectory(buildDirectory);

        EditorUserBuildSettings.SwitchActiveBuildTarget(BuildTargetGroup.Android, BuildTarget.Android);
        PlayerSettings.productName = "INJECTOR PRO DRIVE";
        PlayerSettings.companyName = "INJECTOR PRO";
        PlayerSettings.applicationIdentifier = "com.hfrdy60.injectorpro.drivegame";
        PlayerSettings.defaultInterfaceOrientation = UIOrientation.LandscapeLeft;
        PlayerSettings.SetScriptingBackend(BuildTargetGroup.Android, ScriptingImplementation.Mono2x);
        PlayerSettings.Android.targetArchitectures = AndroidArchitecture.ARM64;
        PlayerSettings.Android.minSdkVersion = AndroidSdkVersions.AndroidApiLevel23;
        PlayerSettings.stripEngineCode = true;
        PlayerSettings.runInBackground = true;

        string scenePath = Path.Combine(projectRoot, "Assets/Scenes/DriveGame.unity");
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
}
#endif

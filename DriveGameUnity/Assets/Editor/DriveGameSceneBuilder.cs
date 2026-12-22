#if UNITY_EDITOR
using UnityEditor;
using UnityEditor.SceneManagement;
using UnityEngine;
using UnityEngine.SceneManagement;
using System.IO;

public static class DriveGameSceneBuilder
{
    [MenuItem("INJECTOR PRO/Create Drive Game Scene")]
    public static void CreateScene()
    {
        if (!Directory.Exists("Assets/Scenes")) Directory.CreateDirectory("Assets/Scenes");
        Scene scene = EditorSceneManager.NewScene(NewSceneSetup.EmptyScene, NewSceneMode.Single);
        var root = new GameObject("DriveGameBootstrap");
        root.AddComponent<DriveGameBootstrap>();
        const string scenePath = "Assets/Scenes/DriveGame.unity";
        EditorSceneManager.SaveScene(scene, scenePath);
        EditorBuildSettings.scenes = new[]
        {
            new EditorBuildSettingsScene(scenePath, true)
        };
        AssetDatabase.SaveAssets();
        Debug.Log("INJECTOR PRO Drive Game scene created and added to Build Settings.");
    }
}
#endif

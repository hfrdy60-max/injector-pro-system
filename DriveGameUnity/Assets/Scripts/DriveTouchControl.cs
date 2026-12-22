using UnityEngine;
using UnityEngine.EventSystems;
using System;

public sealed class DriveTouchControl : MonoBehaviour, IPointerDownHandler, IPointerUpHandler, IPointerExitHandler
{
    private Action<bool> callback;
    private bool pressed;

    public void Bind(Action<bool> onChanged) { callback = onChanged; }

    public void OnPointerDown(PointerEventData eventData)
    {
        pressed = true;
        callback?.Invoke(true);
    }

    public void OnPointerUp(PointerEventData eventData) { Release(); }
    public void OnPointerExit(PointerEventData eventData) { Release(); }

    private void OnDisable() { Release(); }

    private void Release()
    {
        if (!pressed) return;
        pressed = false;
        callback?.Invoke(false);
    }
}

// 轻页 LanPage Windows 图形版启动器（LanPage.exe，窗口程序，不带黑色控制台）
//
// 找到程序旁边的自带 Java 运行时（runtime\bin\javaw.exe）和主程序（app\lanpage.jar），
// 以图形界面入口（com.lanpage.win.GuiEntry）启动。出错时用 Windows 弹窗提示。
package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
	"unsafe"
)

var (
	user32           = syscall.NewLazyDLL("user32.dll")
	procMessageBoxW  = user32.NewProc("MessageBoxW")
)

func messageBox(title, text string) {
	t, _ := syscall.UTF16PtrFromString(title)
	m, _ := syscall.UTF16PtrFromString(text)
	// MB_OK | MB_ICONERROR = 0x10，MB_SETFOREGROUND = 0x10000
	procMessageBoxW.Call(0, uintptr(unsafe.Pointer(m)), uintptr(unsafe.Pointer(t)), 0x00000010|0x00010000)
}

func main() {
	exe, err := os.Executable()
	if err != nil {
		messageBox("轻页 LanPage", "无法定位程序自身路径："+err.Error())
		os.Exit(1)
	}
	if resolved, e := filepath.EvalSymlinks(exe); e == nil {
		exe = resolved
	}
	home := filepath.Dir(exe)

	java := filepath.Join(home, "runtime", "bin", "javaw.exe")
	jar := filepath.Join(home, "app", "lanpage.jar")
	if info, err := os.Stat(java); err != nil || info.IsDir() {
		messageBox("轻页 LanPage", "找不到自带的 Java 运行时：\n"+java+"\n\n请确认 LanPage.exe 和 runtime、app 文件夹在同一个目录里（不要单独把 exe 拷出来）。")
		os.Exit(1)
	}
	if info, err := os.Stat(jar); err != nil || info.IsDir() {
		messageBox("轻页 LanPage", "找不到主程序文件：\n"+jar+"\n\n请确认 LanPage.exe 和 app 文件夹在同一个目录里。")
		os.Exit(1)
	}

	args := []string{
		"-Dfile.encoding=UTF-8",
		"-Duser.language=zh",
		"-Duser.region=CN",
		"-Xms16m",
		"-Xmx256m",
		"-cp", jar,
		"com.lanpage.win.GuiEntry",
	}
	args = append(args, os.Args[1:]...)

	cmd := exec.Command(java, args...)
	cmd.Dir = home
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	if err := cmd.Start(); err != nil {
		messageBox("轻页 LanPage", "启动失败："+err.Error())
		os.Exit(1)
	}
	// 启动器等图形界面退出后再结束，便于任务管理器里能看到进程
	_ = cmd.Wait()
}

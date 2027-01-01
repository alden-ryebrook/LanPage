// 轻页 LanPage Windows 命令行版启动器（LanPage-CMD.exe，控制台程序）
//
// 找到程序旁边的自带 Java 运行时（runtime\bin\java.exe）和主程序（app\lanpage.jar），
// 以 UTF-8 控制台运行命令行版（com.lanpage.win.MainKt），参数原样传下去。
// 不带参数双击时等同执行 `serve`（启动服务）。
package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"unicode/utf16"
	"unsafe"
)

var (
	kernel32                 = syscall.NewLazyDLL("kernel32.dll")
	procSetConsoleOutputCP   = kernel32.NewProc("SetConsoleOutputCP")
	procSetConsoleCP         = kernel32.NewProc("SetConsoleCP")
	procSetConsoleTitleW     = kernel32.NewProc("SetConsoleTitleW")
	procGetConsoleWindow     = kernel32.NewProc("GetConsoleWindow")
	procGetConsoleProcessList = kernel32.NewProc("GetConsoleProcessList")
)

func setConsoleUTF8() {
	procSetConsoleOutputCP.Call(65001)
	procSetConsoleCP.Call(65001)
}

func setTitle(title string) {
	u := utf16.Encode([]rune(title))
	u = append(u, 0)
	procSetConsoleTitleW.Call(uintptr(unsafe.Pointer(&u[0])))
}

func pause() {
	// 仅当用户是双击打开（控制台里只有本进程）时暂停，避免窗口闪退看不到错误
	var pids [8]uint32
	n, _, _ := procGetConsoleProcessList.Call(uintptr(unsafe.Pointer(&pids[0])), uintptr(len(pids)))
	if n <= 1 {
		fmt.Print("\n按回车键退出…")
		var b [1]byte
		os.Stdin.Read(b[:])
	}
}

func fail(msg string) {
	fmt.Println()
	fmt.Println("  ✗ " + msg)
	fmt.Println()
	pause()
	os.Exit(1)
}

func main() {
	exe, err := os.Executable()
	if err != nil {
		fail("无法定位程序自身路径：" + err.Error())
	}
	if resolved, e := filepath.EvalSymlinks(exe); e == nil {
		exe = resolved
	}
	home := filepath.Dir(exe)

	setConsoleUTF8()
	setTitle("轻页 LanPage 命令行版 - Ctrl+C 停止服务")

	java := filepath.Join(home, "runtime", "bin", "java.exe")
	jar := filepath.Join(home, "app", "lanpage.jar")
	if info, err := os.Stat(java); err != nil || info.IsDir() {
		fail("找不到自带的 Java 运行时：" + java + "\n    请确认 LanPage-CMD.exe 和 runtime、app 文件夹在同一个目录里（不要单独把 exe 拷出来）。")
	}
	if info, err := os.Stat(jar); err != nil || info.IsDir() {
		fail("找不到主程序文件：" + jar + "\n    请确认 LanPage-CMD.exe 和 app 文件夹在同一个目录里。")
	}

	jvmArgs := []string{
		"-Dfile.encoding=UTF-8",
		"-Dstdout.encoding=UTF-8",
		"-Dstderr.encoding=UTF-8",
		"-Dstdin.encoding=UTF-8",
		"-Duser.language=zh",
		"-Duser.region=CN",
		"-Dsun.stdout.encoding=UTF-8",
		"-Dsun.stderr.encoding=UTF-8",
		"-Xms16m",
		"-Xmx128m",
		"-cp", jar,
		"com.lanpage.win.MainKt",
	}
	extra := os.Args[1:]
	if len(extra) == 0 {
		extra = []string{"serve"}
	}
	args := append(jvmArgs, extra...)

	cmd := exec.Command(java, args...)
	cmd.Dir = home
	cmd.Stdin = os.Stdin
	cmd.Stdout = os.Stdout
	cmd.Stderr = os.Stderr
	// 隐藏子系统不需要窗口；这里保留控制台并让子进程继承同一窗口
	cmd.SysProcAttr = &syscall.SysProcAttr{CreationFlags: 0}
	if err := cmd.Run(); err != nil {
		if ee, ok := err.(*exec.ExitError); ok {
			code := ee.ExitCode()
			fmt.Println()
			if strings.Contains(strings.ToLower(ee.Error()), "exit status") {
				fmt.Printf("  程序已退出（退出码 %d）。\n", code)
			}
			if code != 0 {
				pause()
			}
			os.Exit(code)
		}
		fail("启动失败：" + err.Error())
	}
}
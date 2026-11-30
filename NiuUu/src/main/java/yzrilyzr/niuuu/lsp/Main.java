package yzrilyzr.niuuu.lsp;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;

import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class Main{
	public static void main(String[] args) throws Exception{
		System.setOut(new PrintStream(System.out,true,StandardCharsets.UTF_8));
		System.setErr(new PrintStream(System.err,true,StandardCharsets.UTF_8));
		ServerSocket serverSocket=new ServerSocket();
		serverSocket.setReuseAddress(true);
		int port=Integer.parseInt(args[0]);
		serverSocket.bind(new InetSocketAddress(port));
		ExecutorService executorService=Executors.newCachedThreadPool();
		System.out.println("LSP Server listening on port "+port);
		while(true){
			Socket s=serverSocket.accept();
			System.out.println("accepted:"+s.getRemoteSocketAddress());
			// 每个客户端在单独线程中处理
			executorService.submit(()->{
				try{
					NiuUuLanguageServer server=new NiuUuLanguageServer();
					Launcher<LanguageClient> launcher=LSPLauncher.createServerLauncher(server,s.getInputStream(),s.getOutputStream());
					server.setLanguageClient(launcher.getRemoteProxy());
					// 启动消息监听（阻塞，直到连接关闭）
					launcher.startListening();
				}catch(Exception e){
					e.printStackTrace();
				}
			});
		}
	}
}

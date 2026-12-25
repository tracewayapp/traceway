//! The listeners and the connections they accept.

use std::{convert::Infallible, io, net::SocketAddr, time::Duration};

use axum::{Router, body::Body, extract::ConnectInfo, http::Request};
use hyper::server::conn::http1;
use hyper_util::{
    rt::{TokioIo, TokioTimer},
    server::graceful::GracefulShutdown,
};
use socket2::{Domain, Protocol, SockAddr, Socket, Type};
use tokio::{
    net::{TcpListener, TcpStream},
    sync::watch,
};
use tower::ServiceExt;

/// How long a connection may take to send a request head, and so how long it may idle between two
/// requests. Longer than the 60 seconds load balancers keep their connections, or they would send a
/// request into a connection that is being closed.
const HEAD_TIMEOUT: Duration = Duration::from_secs(120);
const MAX_HEAD: usize = 1 << 20;
const MAX_HEADERS: usize = 500;
const BACKLOG: i32 = 1024;

/// Binds `port` on every address, without accepting connections yet: while the server migrates its
/// databases a client is refused and tries another instance, instead of waiting for an answer.
pub fn reserve(port: u16) -> io::Result<Socket> {
    let bind = |domain, address: SocketAddr| {
        let socket = Socket::new(domain, Type::STREAM, Some(Protocol::TCP))?;
        socket.set_nonblocking(true)?;
        socket.set_reuse_address(true)?;
        if domain == Domain::IPV6 {
            socket.set_only_v6(false)?;
        }
        socket.bind(&SockAddr::from(address))?;
        Ok::<_, io::Error>(socket)
    };
    match bind(Domain::IPV6, ([0u16; 8], port).into()) {
        // The host has no IPv6.
        Err(error) if error.raw_os_error() == Some(libc::EAFNOSUPPORT) => {
            bind(Domain::IPV4, ([0u8; 4], port).into())
        }
        result => result,
    }
}

pub fn listen(socket: Socket) -> io::Result<TcpListener> {
    socket.listen(BACKLOG)?;
    TcpListener::from_std(socket.into())
}

/// Serves connections until `stop` changes, then lets the requests under way finish.
pub async fn serve(listener: TcpListener, router: Router, mut stop: watch::Receiver<bool>) {
    let connections = GracefulShutdown::new();
    loop {
        let accepted = tokio::select! {
            accepted = listener.accept() => accepted,
            _ = stop.changed() => break,
        };
        match accepted {
            Ok((stream, peer)) => spawn(stream, peer, router.clone(), &connections),
            // Out of file descriptors, most likely: closing connections give some back.
            Err(_) => tokio::time::sleep(Duration::from_millis(100)).await,
        }
    }
    drop(listener);
    connections.shutdown().await;
}

fn spawn(stream: TcpStream, peer: SocketAddr, router: Router, connections: &GracefulShutdown) {
    let _ = stream.set_nodelay(true);
    let service = hyper::service::service_fn(move |mut request: Request<hyper::body::Incoming>| {
        request.extensions_mut().insert(ConnectInfo(peer));
        let router = router.clone();
        async move { Ok::<_, Infallible>(answer(router, request.map(Body::new)).await) }
    });
    let connection = http1::Builder::new()
        .timer(TokioTimer::new())
        .header_read_timeout(HEAD_TIMEOUT)
        .max_buf_size(MAX_HEAD)
        .max_headers(MAX_HEADERS)
        .serve_connection(TokioIo::new(stream), service);
    // A connection fails when its client breaks off, which is not this server's error.
    tokio::spawn(connections.watch(connection));
}

async fn answer(router: Router, request: Request<Body>) -> axum::response::Response {
    router
        .oneshot(request)
        .await
        .unwrap_or_else(|never| match never {})
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::routing::get;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    #[tokio::test]
    async fn a_reserved_port_refuses_until_it_listens() {
        let socket = reserve(0).unwrap();
        let port = socket.local_addr().unwrap().as_socket().unwrap().port();
        let connect = || TcpStream::connect(("127.0.0.1", port));
        assert!(connect().await.is_err());
        let _listener = listen(socket).unwrap();
        assert!(connect().await.is_ok());
    }

    #[tokio::test]
    async fn a_stop_lets_the_request_under_way_finish() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let (stop, stopped) = watch::channel(false);
        let router = Router::new().route(
            "/",
            get(|| async {
                tokio::time::sleep(Duration::from_millis(100)).await;
                "done"
            }),
        );
        let server = tokio::spawn(serve(listener, router, stopped));
        let mut client = TcpStream::connect(address).await.unwrap();
        client
            .write_all(b"GET / HTTP/1.1\r\nHost: x\r\n\r\n")
            .await
            .unwrap();
        tokio::time::sleep(Duration::from_millis(30)).await;
        stop.send(true).unwrap();
        let mut answer = String::new();
        client.read_to_string(&mut answer).await.unwrap();
        assert!(answer.ends_with("done"), "{answer}");
        server.await.unwrap();
    }
}

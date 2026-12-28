package br.com.palco.ui;

import javafx.geometry.Bounds;
import javafx.geometry.Point2D;
import javafx.scene.Node;
import javafx.scene.robot.Robot;

/**
 * Utilidades do hover dos cartões da busca e das linhas da Fila (usados pelo
 * preparo preditivo e pelo player armado).
 */
final class Hover {
    private static Robot robot;

    private Hover() {
    }

    /**
     * O ponteiro ainda está dentro do nó? A lista recria as linhas quando o
     * estado muda (selo, seleção, botões); nesse instante o JavaFX entrega um
     * MOUSE_EXITED do nó antigo mesmo com o ponteiro parado sobre a linha nova.
     * Ignorar esse aviso evita desarmar o player armado à toa.
     */
    static boolean pointerInside(Node node) {
        if (node == null || node.getScene() == null) {
            return false;
        }
        try {
            Bounds b = node.localToScreen(node.getBoundsInLocal());
            if (b == null) {
                return false;
            }
            if (robot == null) {
                robot = new Robot();
            }
            Point2D p = robot.getMousePosition();
            return p != null && b.contains(p.getX(), p.getY());
        } catch (RuntimeException e) {
            return false; // sem ambiente gráfico para consultar o ponteiro
        }
    }
}
